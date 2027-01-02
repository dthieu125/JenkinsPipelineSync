package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.model.Action;
import hudson.model.Item;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Objects;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import jenkins.model.Jenkins;
import jenkins.model.TransientActionFactory;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerResponse2;
import org.kohsuke.stapler.verb.POST;

public final class JobSyncAction implements Action {
    private final WorkflowJob job;

    JobSyncAction(WorkflowJob job) { this.job = job; }
    public String getUrlName() { return "pipeline-sync"; }
    public String getDisplayName() { return "Pipeline Sync"; }
    public String getIconFileName() { return "symbol-refresh"; }
    public String getName() { job.checkPermission(Item.READ); return job.getFullName(); }

    public List<JSONObject> getConnections() throws IOException {
        String name = getName();
        return hudson.ExtensionList.lookupSingleton(ConnectionDashboard.class).getRows().stream()
                .filter(row -> name.equals(row.getString("job"))).toList();
    }

    private static String reviewHash(PendingChange change) {
        return change.getBaseHash() + "-" + change.getProposedHash();
    }

    public List<JSONObject> getReviews() {
        if (!job.hasPermission(Item.CONFIGURE)) return List.of();
        var store = PluginImpl.get();
        if (store == null) return List.of();
        return store.listActionableForJob(getName()).stream().map(change ->
                new JSONObject().element("id", change.getId()).element("hash", reviewHash(change))
                        .element("reporter", change.getReportedBy()).element("status",change.getStatus().name())
                        .element("diff",String.join("\n", DiffService.unifiedDiff(
                                change.getOldScript(),change.getProposedScript(),3)))).toList();
    }

    @POST
    public void doApprove(@QueryParameter String id, @QueryParameter String hash, StaplerResponse2 rsp) throws IOException {
        job.checkPermission(Item.CONFIGURE);
        synchronized (SyncService.MUTATION_LOCK) {
            PendingChange change = PluginImpl.get().get(id);
            if (change == null || !getName().equals(change.getJobFullName())
                    || !Objects.equals(reviewHash(change),hash)) {
                rsp.sendError(409, "Refresh the proposal before applying");
                return;
            }
            JSONObject result = SyncService.pushForActor(SyncActor.user(SyncService.currentUserId()), id, false);
            if (!List.of("APPLIED","UNCHANGED").contains(result.optString("status"))) {
                rsp.sendError(409, "Cannot apply this proposal. Check validation or ask an administrator to resolve a stale change.");
                return;
            }
        }
        rsp.sendRedirect(".");
    }

    public boolean isAdministrator() { return Jenkins.get().hasPermission(Jenkins.ADMINISTER); }
    public boolean isInline() { job.checkPermission(Item.READ); return SyncService.currentScript(job) != null; }
    public List<String> getAgents() { return AgentExport.nodes(); }
    public String getDestination() { return AgentExport.destination(job); }
    public JSONObject getExportSettings() throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        return AgentExport.read(job);
    }

    @POST
    public void doExportAgent(@QueryParameter String node, StaplerResponse2 rsp) throws IOException, InterruptedException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        if (node == null) { rsp.sendError(400); return; }
        try {
            AgentExport.configure(job,node);
            rsp.sendRedirect(".");
        } catch (IllegalArgumentException ex) {
            rsp.sendError(400,"Select an existing agent for an inline job");
        }
    }

    public void doDownload(StaplerResponse2 rsp) throws IOException {
        job.checkPermission(Item.READ);
        String url = Jenkins.get().getRootUrl();
        if (url == null) {
            rsp.sendError(400, "Set the Jenkins URL first");
            return;
        }
        rsp.setContentType("application/zip");
        String filename = job.getName() + ".zip";
        String encoded = java.net.URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+","%20");
        rsp.setHeader("Content-Disposition","attachment; filename=\"" + filename.replaceAll("[^A-Za-z0-9._ -]", "_")
                + "\"; filename*=UTF-8''" + encoded);
        rsp.setHeader("Cache-Control","no-store");
        try (var input = JobSyncAction.class.getResourceAsStream("client.ps1");
                var zip = new ZipOutputStream(rsp.getOutputStream())) {
            if (input == null) throw new IOException("PowerShell client missing");
            zip.putNextEntry(new ZipEntry("setup.ps1"));
            input.transferTo(zip);
            zip.putNextEntry(new ZipEntry("job.json"));
            zip.write(new JSONObject().element("job", getName()).element("url",url)
                    .toString().getBytes(StandardCharsets.UTF_8));

        }
    }

    @Extension
    public static final class Factory extends TransientActionFactory<WorkflowJob> {
        @Override public Class<WorkflowJob> type() { return WorkflowJob.class; }
        @Override public Collection<? extends Action> createFor(WorkflowJob job) {
            return List.of(new JobSyncAction(job));
        }
    }
}

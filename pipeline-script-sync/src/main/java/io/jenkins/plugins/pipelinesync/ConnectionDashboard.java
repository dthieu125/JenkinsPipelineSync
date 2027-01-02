package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.model.Item;
import hudson.model.RootAction;
import hudson.security.ACL;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Set;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerResponse2;
import org.kohsuke.stapler.verb.POST;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;

/** Windows clients authenticate as Jenkins users. Never trust a client-supplied owner or timestamp. */
@Extension
public final class ConnectionDashboard implements RootAction {
    private JSONObject links;
    private long saved;

    public String getUrlName() { return "pipeline-sync"; }
    public String getDisplayName() { return "Pipeline Sync"; }
    public String getIconFileName() { return ACL.isAnonymous2(Jenkins.getAuthentication2()) ? null : "symbol-refresh"; }

    public boolean isAdministrator() { return Jenkins.get().hasPermission(Jenkins.ADMINISTER); }

    private Path file() {
        return Jenkins.get().getRootDir().toPath().resolve("pipeline-sync-connections.json");
    }

    private JSONObject links() throws IOException {
        if (links == null) links = Files.exists(file()) ? JSONObject.fromObject(Files.readString(file())) : new JSONObject();
        return links;
    }

    private void save() throws IOException {
        Path temp = Files.createTempFile(Jenkins.get().getRootDir().toPath(), "connections", ".tmp");
        try {
            Files.writeString(temp, links.toString());
            Files.move(temp, file(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            saved = System.currentTimeMillis();
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static String connection(long age) {
        return age <= 30000 ? "Online" : age <= 90000 ? "Unstable" : "Offline";
    }

    static WorkflowJob visible(String name) {
        WorkflowJob job = Jenkins.get().getItemByFullName(name, WorkflowJob.class);
        return job != null && job.getFullName().equals(name) && job.hasPermission(Item.READ) ? job : null;
    }

    synchronized JSONObject heartbeat(JSONObject body) throws IOException {
        String owner = SyncService.currentUserId();
        String device = body.optString("device");
        JSONArray rows = body.optJSONArray("links");
        if (!device.matches("[a-zA-Z0-9_.-]{1,128}") || rows == null || rows.size() > 500)
            return new JSONObject().element("status", "BAD_REQUEST");
        long now = System.currentTimeMillis();
        JSONObject updates = new JSONObject();
        JSONArray allowed = new JSONArray();
        boolean dirty = now - saved >= 60000;
        for (Object value : rows) {
            if (!(value instanceof JSONObject row)) return new JSONObject().element("status", "BAD_REQUEST");
            String name = row.optString("job");
            String folder = row.optString("folder");
            String state = row.optString("state");
            if (name.isBlank() || folder.isBlank() || folder.length() > 1024 ||
                    !Set.of("Synced","Pending","Conflict","Error","Unknown").contains(state))
                return new JSONObject().element("status","BAD_REQUEST");
            String mode = row.optString("mode","Review");
            if (!Set.of("Review","Auto","Download").contains(mode)) return new JSONObject().element("status","BAD_REQUEST");
            if (visible(name) == null) {
                if (body.optBoolean("check")) continue;
                return new JSONObject().element("status","FORBIDDEN");
            }
            String key = SyncService.scriptHash(List.of(owner, device, name, folder).stream()
                    .map(s -> s.length() + ":" + s).collect(java.util.stream.Collectors.joining()));
            JSONObject prev = links().optJSONObject(key);
            if (body.optBoolean("check")) {
                if (prev != null) allowed.add(folder);
                continue;
            }
            if (prev == null && !body.optBoolean("register")) continue;
            if (prev == null && links.size() + updates.size() >= 5000)
                return new JSONObject().element("status","LIMIT_REACHED");
            long last = prev == null ? 0 : prev.optLong("last");
            long seen = row.optBoolean("offline") ? 0 : now;
            dirty |= prev == null || !mode.equals(prev.optString("mode")) || !state.equals(prev.optString("state")) || seen == 0;
            updates.element(key, new JSONObject().element("owner",owner).element("device",device)
                    .element("job",name).element("mode",mode).element("folder",folder).element("state",state)
                    .element("seen",seen).element("last",(seen > 0 || body.optBoolean("register")) && state.equals("Synced") ? now : last));
        }
        if (body.optBoolean("check")) return new JSONObject().element("status","OK").element("allowed",allowed);
        links().putAll(updates);
        if (dirty) save();
        return new JSONObject().element("status","OK");
    }

    @POST
    public synchronized void doDisconnect(@QueryParameter String id, StaplerResponse2 rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.READ);
        JSONObject row = id == null ? null : links().optJSONObject(id);
        if (row == null || ACL.isAnonymous2(Jenkins.getAuthentication2()) ||
                !(Jenkins.get().hasPermission(Jenkins.ADMINISTER) ||
                  (SyncService.currentUserId().equals(row.getString("owner")) && visible(row.getString("job")) != null))) {
            rsp.sendError(403);
            return;
        }
        links.remove(id);
        save();
        rsp.sendRedirect(".");
    }

    public List<JSONObject> getAgentExports() throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        List<JSONObject> exports = new java.util.ArrayList<>();
        for (WorkflowJob job : Jenkins.get().getAllItems(WorkflowJob.class)) {
            JSONObject data = AgentExport.read(job);
            if (!data.has("node")) continue;
            var agent = Jenkins.get().getComputer(data.getString("node"));
            exports.add(new JSONObject().element("job",job.getFullName()).element("url",job.getUrl())
                    .element("node",data.getString("node")).element("path",AgentExport.destination(job))
                    .element("connection",agent != null && agent.isOnline() ? "Online" : "Offline")
                    .element("time",data.optString("time","Waiting for export")));
        }
        return exports;
    }

    public synchronized List<JSONObject> getRows() throws IOException {
        Jenkins.get().checkPermission(Jenkins.READ);
        List<JSONObject> rows = new java.util.ArrayList<>();
        if (ACL.isAnonymous2(Jenkins.getAuthentication2())) return rows;
        boolean admin = Jenkins.get().hasPermission(Jenkins.ADMINISTER);
        for (Object id : links().keySet()) {
            JSONObject link = links.getJSONObject((String) id);
            WorkflowJob job = visible(link.getString("job"));
            if (job == null) continue;
            boolean own = admin || SyncService.currentUserId().equals(link.getString("owner"));
            long last = link.getLong("last");
            rows.add(new JSONObject().element("job",job.getFullName()).element("url",job.getUrl())
                    .element("id",own ? id : "").element("mode",link.optString("mode","Review"))
                    .element("folder",own ? link.getString("folder") : "Private")
                    .element("device",link.getString("device")).element("state",link.getString("state"))
                    .element("last",last == 0 ? "Never" : java.time.Instant.ofEpochMilli(last).toString())
                    .element("connection",connection(System.currentTimeMillis()-link.getLong("seen"))));
        }
        return rows;
    }
}

package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.model.Action;
import hudson.model.Item;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import jenkins.model.Jenkins;
import jenkins.model.TransientActionFactory;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.kohsuke.stapler.StaplerResponse2;

public final class JobSyncAction implements Action {
    private final WorkflowJob job;

    JobSyncAction(WorkflowJob job) { this.job = job; }
    public String getUrlName() { return "pipeline-sync"; }
    public String getDisplayName() { return "Pipeline Sync"; }
    public String getIconFileName() { return "symbol-refresh"; }
    public String getName() { job.checkPermission(Item.READ); return job.getFullName(); }

    public void doDownload(StaplerResponse2 rsp) throws IOException {
        job.checkPermission(Item.READ);
        String url = Jenkins.get().getRootUrl();
        if (url == null) {
            rsp.sendError(400, "Set the Jenkins URL first");
            return;
        }
        rsp.setContentType("application/zip");
        rsp.setHeader("Content-Disposition","attachment; filename=pipeline-sync.zip");
        rsp.setHeader("Cache-Control","no-store");
        try (var input = JobSyncAction.class.getResourceAsStream("client.ps1");
                var zip = new ZipOutputStream(rsp.getOutputStream())) {
            if (input == null) throw new IOException("Windows client missing");
            zip.putNextEntry(new ZipEntry("client.ps1"));
            input.transferTo(zip);
            zip.putNextEntry(new ZipEntry("job.json"));
            zip.write(new JSONObject().element("job", getName()).element("url",url)
                    .toString().getBytes(StandardCharsets.UTF_8));
            zip.putNextEntry(new ZipEntry("setup.bat"));
            zip.write(("@echo off\r\npowershell.exe -NoProfile -File \"%~dp0client.ps1\" -Setup\r\npause\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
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

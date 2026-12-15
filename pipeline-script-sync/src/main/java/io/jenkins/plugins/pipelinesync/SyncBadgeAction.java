package io.jenkins.plugins.pipelinesync;

import hudson.model.Action;

/**
 * Invisible holder action: makes the change list reachable at
 * /job/&lt;name&gt;/script-sync/ and shows a pending-changes count next to the
 * job name when PENDING entries exist.
 */
public class SyncBadgeAction implements Action {

    private final String jobFullName;

    public SyncBadgeAction() {
        this(null);
    }

    public SyncBadgeAction(String jobFullName) {
        this.jobFullName = jobFullName;
    }

    @Override
    public String getIconFileName() {
        return "symbol-logo.svg plugin-pipeline-script-sync";
    }

    @Override
    public String getDisplayName() {
        PluginImpl store = PluginImpl.get();
        if (jobFullName != null && store != null) {
            int jobCount = store.listForJob(jobFullName).size();
            if (jobCount > 0) {
                return "Script Sync (" + jobCount + ")";
            }
        }
        int count = store == null ? 0 : store.pendingCount();
        if (count == 0) {
            return "Script Sync";
        }
        return "Script Sync (" + count + ")";
    }

    @Override
    public String getUrlName() {
        return "script-sync";
    }

    public String getJobFullName() {
        return jobFullName;
    }

    public java.util.List<PendingChange> getChanges() {
        PluginImpl store = PluginImpl.get();
        if (store == null || jobFullName == null) {
            return java.util.Collections.emptyList();
        }
        return store.listForJob(jobFullName);
    }
}

package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.model.ManagementLink;
import jenkins.model.Jenkins;
import org.kohsuke.stapler.StaplerRequest;
import org.kohsuke.stapler.StaplerResponse;

/**
 * "Manage Jenkins > Script Sync" dashboard listing every tracked change with
 * side-by-side diffs and Push/Dismiss actions.
 */
@Extension
public class SyncDashboard extends ManagementLink {

    public static final String URL = "script-sync";

    @Override
    public String getUrlName() {
        return URL;
    }

    @Override
    public String getDisplayName() {
        PluginImpl store = PluginImpl.get();
        int count = store == null ? 0 : store.pendingCount();
        if (count > 0) {
            return "Script Sync (" + count + ")";
        }
        return "Script Sync";
    }

    @Override
    public String getIconFileName() {
        return "symbol-logo.svg plugin-pipeline-script-sync";
    }

    @Override
    public String getDescription() {
        return "Review and apply local pipeline script changes reported by the watcher";
    }

    @Override
    public Category getCategory() {
        return Category.TOOLS;
    }

    public PluginImpl getStore() {
        return PluginImpl.get();
    }

    /** Serves /manage/script-sync/change/<id>/ — the diff detail page for one change. */
    public ChangeDetail getChange(String id) {
        PluginImpl store = PluginImpl.get();
        PendingChange c = store == null ? null : store.get(id);
        return c == null ? null : new ChangeDetail(c);
    }

    public void doPrune(StaplerRequest req, StaplerResponse rsp) throws Exception {
        SyncService.checkAdminPermission();
        PluginImpl store = PluginImpl.get();
        if (store != null) {
            store.pruneOldEntries(SyncService.TERMINAL_RETENTION_MS);
            store.saveQuietly();
        }
        rsp.sendRedirect2(req.getContextPath() + "/manage/" + URL + "/");
    }

    /** View model for changeDetail.jelly. */
    public static class ChangeDetail {

        private final PendingChange change;

        public ChangeDetail(PendingChange change) {
            this.change = change;
        }

        public PendingChange getChange() {
            return change;
        }

        public String getUnified() {
            return String.join("\n", DiffService.unifiedDiff(
                    change.getOldScript(), change.getProposedScript(), 3));
        }
    }
}

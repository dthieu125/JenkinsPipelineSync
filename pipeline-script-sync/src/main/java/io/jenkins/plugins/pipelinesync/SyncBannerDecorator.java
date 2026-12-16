package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.model.Descriptor;
import hudson.model.PageDecorator;
import jenkins.model.Jenkins;

/**
 * Injects the pending-changes banner into every Jenkins page (header.jelly
 * is included automatically by lib/layout). Only admins see the banner since
 * the review pages require ADMINISTER permission.
 */
@Extension
public class SyncBannerDecorator extends PageDecorator {

    public int getPendingCount() {
        Jenkins jenkins = Jenkins.getInstanceOrNull();
        if (jenkins == null || !jenkins.hasPermission(Jenkins.ADMINISTER)) {
            return 0;
        }
        PluginImpl store = PluginImpl.get();
        return store == null ? 0 : store.pendingCount();
    }

    public String getDashboardUrl() {
        String root = null;
        try {
            root = Jenkins.get().getRootUrlFromRequest();
        } catch (RuntimeException ignored) {
            // No current request bound (e.g. background rendering).
        }
        if (root == null) {
            root = Jenkins.get().getRootUrl();
        }
        if (root == null) {
            root = "/";
        }
        if (!root.endsWith("/")) {
            root = root + "/";
        }
        return root + "manage/" + SyncDashboard.URL + "/";
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<PageDecorator> {
    }
}

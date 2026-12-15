package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.model.Descriptor;
import hudson.model.PageDecorator;
import jenkins.model.Jenkins;

/**
 * Injects the pending-changes banner into every Jenkins page (header.jelly
 * is included automatically by lib/layout).
 */
@Extension
public class SyncBannerDecorator extends PageDecorator {

    public int getPendingCount() {
        PluginImpl store = PluginImpl.get();
        return store == null ? 0 : store.pendingCount();
    }

    public String getDashboardUrl() {
        String root = Jenkins.get().getRootUrl();
        return root + "manage/" + SyncDashboard.URL + "/";
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<PageDecorator> {
    }
}

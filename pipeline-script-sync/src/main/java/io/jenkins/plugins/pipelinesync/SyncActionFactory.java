package io.jenkins.plugins.pipelinesync;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.Action;
import hudson.model.Job;
import jenkins.model.TransientActionFactory;
import java.util.Collection;
import java.util.Collections;

/**
 * Adds the "Script Sync" action link to every Pipeline job that has
 * actionable (PENDING/STALE) local changes.
 */
public class SyncActionFactory extends TransientActionFactory<Job> {

    @Override
    public Class<Job> type() {
        return Job.class;
    }

    @NonNull
    @Override
    public Collection<? extends Action> createFor(@NonNull Job target) {
        PluginImpl store = PluginImpl.get();
        if (store == null || store.listForJob(target.getFullName()).isEmpty()) {
            return Collections.emptyList();
        }
        return Collections.singleton(new SyncBadgeAction(target.getFullName()));
    }
}

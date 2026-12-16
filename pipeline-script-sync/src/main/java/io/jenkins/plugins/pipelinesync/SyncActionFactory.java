package io.jenkins.plugins.pipelinesync;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.model.Action;
import java.util.Collection;
import java.util.Collections;
import jenkins.model.TransientActionFactory;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;

/**
 * Adds the "Script Sync" action link to every Pipeline job that has
 * actionable (PENDING/STALE) local changes.
 */
@Extension
public class SyncActionFactory extends TransientActionFactory<WorkflowJob> {

    @Override
    public Class<WorkflowJob> type() {
        return WorkflowJob.class;
    }

    @NonNull
    @Override
    public Collection<? extends Action> createFor(@NonNull WorkflowJob target) {
        PluginImpl store = PluginImpl.get();
        if (store == null || store.actionableCountForJob(target.getFullName()) == 0) {
            return Collections.emptyList();
        }
        return Collections.singleton(new SyncBadgeAction(target.getFullName()));
    }
}

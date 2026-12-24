package io.jenkins.plugins.pipelinesync;

import hudson.model.Item;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.Permission;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;

/**
 * Item-level permission checks for non-admin Jenkins users and scope checks
 * for device tokens. Admin actors keep full authority.
 */
final class SyncPermissions {

    private SyncPermissions() {
    }

    /** True when the actor may discover/read the job's script. */
    static boolean canRead(SyncActor actor, WorkflowJob job) {
        if (actor == null || job == null) {
            return false;
        }
        if (actor.isDevice()) {
            return ScopeMatcher.allows(actor.getScopes(), job.getFullName());
        }
        return hasItemPermission(actor, job, Item.READ);
    }

    /** True when the actor may report or push changes for the job. */
    static boolean canConfigure(SyncActor actor, WorkflowJob job) {
        if (actor == null || job == null) {
            return false;
        }
        if (actor.isDevice()) {
            return false;
        }
        return hasItemPermission(actor, job, Item.CONFIGURE);
    }

    /** Device actors may report (within scope); non-admin users need Item.CONFIGURE. */
    static boolean canReport(SyncActor actor, WorkflowJob job, boolean jobResolvedInSystemContext) {
        if (actor == null || job == null) {
            return false;
        }
        if (actor.isDevice()) {
            return ScopeMatcher.allows(actor.getScopes(), job.getFullName());
        }
        if (jobResolvedInSystemContext) {
            return hasItemPermission(actor, job, Item.CONFIGURE);
        }
        return hasItemPermission(actor, job, Item.CONFIGURE);
    }

    private static boolean hasItemPermission(SyncActor actor, WorkflowJob job, Permission permission) {
        if (actor.isAdmin()) {
            return true;
        }
        if (actor.isDevice()) {
            return false;
        }
        String userId = actor.getUserId();
        if (userId == null || userId.trim().isEmpty()) {
            return false;
        }
        User user = User.getById(userId, false);
        if (user == null) {
            user = User.getById(userId, true);
        }
        if (user == null) {
            return false;
        }
        try (ACLContext ignored = ACL.as2(user.impersonate2())) {
            return job.hasPermission(permission);
        } catch (RuntimeException e) {
            return false;
        }
    }
}

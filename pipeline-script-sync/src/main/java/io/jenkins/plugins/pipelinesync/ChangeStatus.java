package io.jenkins.plugins.pipelinesync;

/**
 * Status of a locally reported pipeline change.
 */
public enum ChangeStatus {
    /** Waiting for review on the Script Sync dashboard. */
    PENDING,
    /** The Jenkins-side script changed after this change was reported; diff was recomputed. */
    STALE,
    /** Pushed into the Jenkins job. */
    APPLIED,
    /** Rejected by a reviewer. */
    DISMISSED
}

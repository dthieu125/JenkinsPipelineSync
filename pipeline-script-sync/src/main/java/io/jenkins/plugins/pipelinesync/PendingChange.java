package io.jenkins.plugins.pipelinesync;

import hudson.Util;

/**
 * A single pending local-file change reported by the local watcher.
 * Persisted via XStream; must keep a no-argument constructor.
 */
public class PendingChange {

    /** Stable identifier (random UUID) used in URLs. */
    private String id;
    /** Full name of the target job (supports folders, e.g. "folder/job"). */
    private String jobFullName;
    /** Absolute or relative path of the local file on the reporter's machine. */
    private String localPath;
    /** SHA-256 of the Jenkins-side script at report time (conflict detection). */
    private String baseHash;
    /** SHA-256 of the proposed (local) script. */
    private String proposedHash;
    /** Snapshot of the Jenkins-side script at report time. */
    private String oldScript;
    /** The proposed script content coming from the local file. */
    private String proposedScript;
    /** Current state. */
    private ChangeStatus status = ChangeStatus.PENDING;
    /** Epoch millis when reported. */
    private long reportedAt;
    /** Epoch millis of the last update. */
    private long updatedAt;
    /** Jenkins user id that reported the change. */
    private String reportedBy;
    /** Free-form note from the reporter. */
    private String note;

    public PendingChange() {
    }

    public PendingChange(String jobFullName, String localPath, String baseHash, String proposedHash,
                         String oldScript, String proposedScript, String reportedBy, String note) {
        this.id = Util.getDigestOf(jobFullName + "|" + System.nanoTime() + "|" + Math.random()).substring(0, 12);
        this.jobFullName = jobFullName;
        this.localPath = localPath;
        this.baseHash = baseHash;
        this.proposedHash = proposedHash;
        this.oldScript = oldScript;
        this.proposedScript = proposedScript;
        this.status = ChangeStatus.PENDING;
        this.reportedAt = System.currentTimeMillis();
        this.updatedAt = this.reportedAt;
        this.reportedBy = reportedBy;
        this.note = note;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getJobFullName() {
        return jobFullName;
    }

    public void setJobFullName(String jobFullName) {
        this.jobFullName = jobFullName;
    }

    public String getLocalPath() {
        return localPath;
    }

    public void setLocalPath(String localPath) {
        this.localPath = localPath;
    }

    public String getBaseHash() {
        return baseHash;
    }

    public void setBaseHash(String baseHash) {
        this.baseHash = baseHash;
    }

    public String getProposedHash() {
        return proposedHash;
    }

    public void setProposedHash(String proposedHash) {
        this.proposedHash = proposedHash;
    }

    public String getOldScript() {
        return oldScript;
    }

    public void setOldScript(String oldScript) {
        this.oldScript = oldScript;
    }

    public String getProposedScript() {
        return proposedScript;
    }

    public void setProposedScript(String proposedScript) {
        this.proposedScript = proposedScript;
    }

    public ChangeStatus getStatus() {
        return status;
    }

    public void setStatus(ChangeStatus status) {
        this.status = status;
        this.updatedAt = System.currentTimeMillis();
    }

    public long getReportedAt() {
        return reportedAt;
    }

    public void setReportedAt(long reportedAt) {
        this.reportedAt = reportedAt;
    }

    public long getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(long updatedAt) {
        this.updatedAt = updatedAt;
    }

    public String getReportedBy() {
        return reportedBy;
    }

    public void setReportedBy(String reportedBy) {
        this.reportedBy = reportedBy;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }
}

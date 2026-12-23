package io.jenkins.plugins.pipelinesync;

/** Immutable-by-convention snapshot of one applied job script version; XStream-friendly. */
public class ScriptVersion {
    private String id;
    private String jobFullName;
    private long revision;
    private String script;
    private String scriptHash;
    private long timestamp;
    private String actor;
    private String source;
    private boolean validationSkipped;
    private String rollbackOfVersionId;

    public ScriptVersion() {
    }

    public ScriptVersion(String jobFullName, long revision, String script, String actor,
                         String source, boolean validationSkipped, String rollbackOfVersionId) {
        this.id = java.util.UUID.randomUUID().toString();
        this.jobFullName = jobFullName;
        this.revision = revision;
        this.script = script;
        this.scriptHash = SyncService.scriptHash(script);
        this.timestamp = System.currentTimeMillis();
        this.actor = actor;
        this.source = source;
        this.validationSkipped = validationSkipped;
        this.rollbackOfVersionId = rollbackOfVersionId;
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

    public long getRevision() {
        return revision;
    }

    public void setRevision(long revision) {
        this.revision = revision;
    }

    public String getScript() {
        return script;
    }

    public void setScript(String script) {
        this.script = script;
    }

    public String getScriptHash() {
        return scriptHash;
    }

    public void setScriptHash(String scriptHash) {
        this.scriptHash = scriptHash;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(long timestamp) {
        this.timestamp = timestamp;
    }

    public String getActor() {
        return actor;
    }

    public void setActor(String actor) {
        this.actor = actor;
    }

    public String getSource() {
        return source;
    }

    public void setSource(String source) {
        this.source = source;
    }

    public boolean isValidationSkipped() {
        return validationSkipped;
    }

    public void setValidationSkipped(boolean validationSkipped) {
        this.validationSkipped = validationSkipped;
    }

    public String getRollbackOfVersionId() {
        return rollbackOfVersionId;
    }

    public void setRollbackOfVersionId(String rollbackOfVersionId) {
        this.rollbackOfVersionId = rollbackOfVersionId;
    }

    public int getScriptChars() {
        return script == null ? 0 : script.length();
    }

    public String getShortHash() {
        if (scriptHash == null) {
            return "";
        }
        return scriptHash.length() <= 12 ? scriptHash : scriptHash.substring(0, 12);
    }
}

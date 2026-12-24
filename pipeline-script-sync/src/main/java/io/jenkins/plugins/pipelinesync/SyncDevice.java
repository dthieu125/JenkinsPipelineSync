package io.jenkins.plugins.pipelinesync;

/**
 * An enrolled Windows device allowed to read scripts and report pending
 * changes. Persisted via XStream; only the SHA-256 token hash is stored,
 * never the raw token.
 */
public class SyncDevice {

    /** Random UUID used for lookups, revoke requests and audit lines. */
    private String id;
    /** Display name, 1 to 128 characters, no ISO control characters. */
    private String name;
    /** Lowercase hex SHA-256 of the full raw device token. */
    private String tokenHash;
    /** Epoch millis when the device was enrolled. */
    private long createdAt;
    /** Jenkins user id of the admin who generated the enrollment code. */
    private String createdBy;
    /** True once revoked. */
    private boolean revoked;
    /** Epoch millis of revocation, 0 while active. */
    private long revokedAt;
    /** Jenkins user id of the revoking admin, empty while active. */
    private String revokedBy;
    /** Epoch millis of the last successful authentication, 0 if never used. */
    private long lastUsedAt;
    /** Job/folder scope patterns; empty or null means all jobs (legacy devices). */
    private java.util.List<String> scopes = new java.util.ArrayList<>();

    public SyncDevice() {
    }

    public java.util.List<String> getScopes() {
        return scopes;
    }

    public void setScopes(java.util.List<String> scopes) {
        this.scopes = scopes == null ? new java.util.ArrayList<>() : new java.util.ArrayList<>(scopes);
    }

    /** Editable comma-separated scope string (blank means all jobs). */
    public String getScopeEditable() {
        return ScopeMatcher.toEditableString(scopes);
    }

    /** Display string for dashboards: "*" for unrestricted devices. */
    public String getScopeDisplay() {
        return ScopeMatcher.display(scopes);
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    /** First eight characters of the id, used for compact display. */
    public String getShortId() {
        return id == null || id.length() <= 8 ? (id == null ? "" : id) : id.substring(0, 8);
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getTokenHash() {
        return tokenHash;
    }

    public void setTokenHash(String tokenHash) {
        this.tokenHash = tokenHash;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public boolean isRevoked() {
        return revoked;
    }

    public void setRevoked(boolean revoked) {
        this.revoked = revoked;
    }

    public long getRevokedAt() {
        return revokedAt;
    }

    public void setRevokedAt(long revokedAt) {
        this.revokedAt = revokedAt;
    }

    public String getRevokedBy() {
        return revokedBy;
    }

    public void setRevokedBy(String revokedBy) {
        this.revokedBy = revokedBy;
    }

    public long getLastUsedAt() {
        return lastUsedAt;
    }

    public void setLastUsedAt(long lastUsedAt) {
        this.lastUsedAt = lastUsedAt;
    }
}

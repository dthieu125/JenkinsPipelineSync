package io.jenkins.plugins.pipelinesync;

/**
 * The single active one-time enrollment code. Persisted via XStream with
 * only the SHA-256 hash of the canonical 32-character Crockford Base32 code,
 * never the raw code.
 */
public class EnrollmentCode {

    /** Lowercase hex SHA-256 of the canonical uppercase code without dashes. */
    private String codeHash;
    /** Epoch millis when the code was generated. */
    private long createdAt;
    /** Epoch millis when the code expires (createdAt + 15 minutes). */
    private long expiresAt;
    /** Jenkins user id of the generating admin. */
    private String createdBy;
    /** Epoch millis of successful enrollment, 0 while unconsumed. */
    private long consumedAt;
    /** Job/folder scope patterns copied to the device on enrollment; empty means all jobs. */
    private java.util.List<String> scopes = new java.util.ArrayList<>();

    public EnrollmentCode() {
    }

    public java.util.List<String> getScopes() {
        return scopes;
    }

    public void setScopes(java.util.List<String> scopes) {
        this.scopes = scopes == null ? new java.util.ArrayList<>() : new java.util.ArrayList<>(scopes);
    }

    public String getScopeDisplay() {
        return ScopeMatcher.display(scopes);
    }

    public String getCodeHash() {
        return codeHash;
    }

    public void setCodeHash(String codeHash) {
        this.codeHash = codeHash;
    }

    public long getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    public long getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(long expiresAt) {
        this.expiresAt = expiresAt;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public long getConsumedAt() {
        return consumedAt;
    }

    public void setConsumedAt(long consumedAt) {
        this.consumedAt = consumedAt;
    }
}

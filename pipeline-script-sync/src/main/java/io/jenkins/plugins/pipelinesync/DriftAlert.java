package io.jenkins.plugins.pipelinesync;

/**
 * Alert recorded when a Jenkins job script changes outside report/push/import
 * flows (for example a direct edit in the Jenkins UI). Persisted via XStream.
 */
public class DriftAlert {

    private String id;
    private String jobFullName;
    private String expectedHash;
    private String actualHash;
    private long detectedAt;
    private long acknowledgedAt;
    private String acknowledgedBy;

    public DriftAlert() {
    }

    public DriftAlert(String jobFullName, String expectedHash, String actualHash, long detectedAt) {
        this.id = java.util.UUID.randomUUID().toString();
        this.jobFullName = jobFullName;
        this.expectedHash = expectedHash;
        this.actualHash = actualHash;
        this.detectedAt = detectedAt;
        this.acknowledgedAt = 0L;
        this.acknowledgedBy = "";
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getJobFullName() { return jobFullName; }
    public void setJobFullName(String jobFullName) { this.jobFullName = jobFullName; }

    public String getExpectedHash() { return expectedHash; }
    public void setExpectedHash(String expectedHash) { this.expectedHash = expectedHash; }

    public String getActualHash() { return actualHash; }
    public void setActualHash(String actualHash) { this.actualHash = actualHash; }

    public long getDetectedAt() { return detectedAt; }
    public void setDetectedAt(long detectedAt) { this.detectedAt = detectedAt; }

    public long getAcknowledgedAt() { return acknowledgedAt; }
    public void setAcknowledgedAt(long acknowledgedAt) { this.acknowledgedAt = acknowledgedAt; }

    public String getAcknowledgedBy() { return acknowledgedBy; }
    public void setAcknowledgedBy(String acknowledgedBy) { this.acknowledgedBy = acknowledgedBy; }

    public boolean isAcknowledged() {
        return acknowledgedAt > 0L;
    }
}

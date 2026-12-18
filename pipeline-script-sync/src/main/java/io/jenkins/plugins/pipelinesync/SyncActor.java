package io.jenkins.plugins.pipelinesync;

/**
 * Immutable principal for API calls: either an authenticated Jenkins admin
 * or an enrolled device authenticated by token.
 */
public final class SyncActor {

    /** Maximum length of the stored reportedBy value ("device:" + 128-char name = 135). */
    public static final int MAX_REPORTED_BY_LENGTH = 160;

    private final boolean device;
    private final String userId;
    private final String deviceId;
    private final String deviceName;

    private SyncActor(boolean device, String userId, String deviceId, String deviceName) {
        this.device = device;
        this.userId = userId;
        this.deviceId = deviceId;
        this.deviceName = deviceName;
    }

    public static SyncActor admin(String userId) {
        String id = userId == null || userId.trim().isEmpty() ? "anonymous" : userId.trim();
        return new SyncActor(false, id, null, null);
    }

    public static SyncActor device(String deviceId, String deviceName) {
        return new SyncActor(true, null, deviceId, deviceName == null ? "" : deviceName);
    }

    public boolean isDevice() {
        return device;
    }

    public String getUserId() {
        return userId;
    }

    public String getDeviceId() {
        return deviceId;
    }

    public String getDeviceName() {
        return deviceName;
    }

    /** Value stored in PendingChange.reportedBy, truncated to 160 characters. */
    public String getReportedBy() {
        String value = device ? "device:" + deviceName : userId;
        return truncate(value, MAX_REPORTED_BY_LENGTH);
    }

    /** Audit log prefix: "user=&lt;id&gt;" for admins, "device=&lt;id&gt; name=&lt;name&gt;" for devices. */
    public String getAuditLabel() {
        return device ? "device=" + deviceId + " name=" + deviceName : "user=" + userId;
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }
}

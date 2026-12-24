package io.jenkins.plugins.pipelinesync;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable principal for API calls: an authenticated Jenkins admin, a
 * non-admin Jenkins user (authorized per item ACL), or an enrolled device
 * authenticated by token.
 */
public final class SyncActor {

    /** Maximum length of the stored reportedBy value ("device:" + 128-char name = 135). */
    public static final int MAX_REPORTED_BY_LENGTH = 160;

    private final boolean device;
    private final boolean admin;
    private final String userId;
    private final String deviceId;
    private final String deviceName;
    private final List<String> scopes;

    private SyncActor(boolean device, boolean admin, String userId, String deviceId, String deviceName,
                      List<String> scopes) {
        this.device = device;
        this.admin = admin;
        this.userId = userId;
        this.deviceId = deviceId;
        this.deviceName = deviceName;
        this.scopes = scopes == null ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(scopes));
    }

    public static SyncActor admin(String userId) {
        String id = userId == null || userId.trim().isEmpty() ? "anonymous" : userId.trim();
        return new SyncActor(false, true, id, null, null, null);
    }

    /** Non-admin Jenkins user authorized through item permissions. */
    public static SyncActor user(String userId) {
        String id = userId == null || userId.trim().isEmpty() ? "anonymous" : userId.trim();
        return new SyncActor(false, false, id, null, null, null);
    }

    /** Legacy device actor scoped to all jobs. */
    public static SyncActor device(String deviceId, String deviceName) {
        return device(deviceId, deviceName, null);
    }

    public static SyncActor device(String deviceId, String deviceName, List<String> scopes) {
        return new SyncActor(true, false, null, deviceId, deviceName == null ? "" : deviceName, scopes);
    }

    public boolean isDevice() {
        return device;
    }

    /** True only for Jenkins.ADMINISTER actors (not non-admin users or devices). */
    public boolean isAdmin() {
        return admin;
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

    public List<String> getScopes() {
        return scopes;
    }

    /** True when a device token may access the given job; always true for user/admin actors. */
    public boolean isJobAllowed(String jobFullName) {
        return !device || ScopeMatcher.allows(scopes, jobFullName);
    }

    /** Value stored in PendingChange.reportedBy, truncated to 160 characters. */
    public String getReportedBy() {
        String value = device ? "device:" + deviceName : userId;
        return truncate(value, MAX_REPORTED_BY_LENGTH);
    }

    /** Audit log prefix: "user=&lt;id&gt;" for users, "device=&lt;id&gt; name=&lt;name&gt;" for devices. */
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

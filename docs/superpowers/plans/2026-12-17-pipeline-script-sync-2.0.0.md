# Pipeline Script Sync 2.0.0 Phase A Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers-subagent-driven-development (recommended) or superpowers-executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make watcher onboarding safe and self-service with one-time enrollment codes, hashed per-device tokens (DPAPI-stored by a Windows setup wizard), admin-first/device-second API authorization, a recursive safe-first-run watcher, setup UI in the dashboard, tests, and 2.0.0 release artifacts.

**Architecture:** Jenkins stores `SyncDevice` and `EnrollmentCode` (hash-only) in the existing XStream plugin XML via `PluginImpl`, owned by a new `SyncAuthService` (generation, enrollment, authentication, revocation, throttle). `ScriptSyncApi` resolves actors admin-first then device via `X-Script-Sync-Token`, enforces an endpoint capability matrix, adds `enroll`/`revoke`, and is crumb-exempt through `ScriptSyncCrumbExclusion`. `SyncDashboard` gains an enrollment section, a one-time code view, and revoke forms. `watcher/setup.ps1` enrolls a machine and writes a DPAPI token file; `watcher/watcher.ps1` becomes recursive, maps relative paths to job full names, never pushes, seeds/reports/skips on first contact, and keeps legacy Basic auth.

**Tech Stack:** Java 17, Jenkins core 2.479.3 (`pipeline-script-sync/pom.xml`, parent 5.31), JUnit 4 + `JenkinsRule` (HtmlUnit `org.htmlunit.*`), Jelly views + CSS, Windows PowerShell 5.1, Maven 3.9.

**Authoritative spec:** `docs/superpowers/specs/2026-12-17-pipeline-script-sync-2.0.0-design.md`.

**Toolchain on this Windows machine:** `java`/`mvn` are not on `PATH` by default. `build.ps1` auto-loads `%USERPROFILE%\tools\env.ps1`. For every direct `mvn` command below run this first in the same PowerShell session:

```powershell
. "$env:USERPROFILE\tools\env.ps1"
cd C:\Users\hieud\OneDrive\Desktop\JenkinsPipelineSync\pipeline-script-sync
```

Then use `mvn -B -Dtest=<Class> test` etc. Working directory for all repo commands: `C:\Users\hieud\OneDrive\Desktop\JenkinsPipelineSync`.

**Task order / commit boundaries** (each task ends with one commit, red then green where tests exist):

| # | Task | # | Task |
|---|---|---|---|
| 1 | `SyncDevice` model | 17 | Dashboard generate-code view |
| 2 | `EnrollmentCode` model | 18 | Dashboard revoke action |
| 3 | `SyncActor` | 19 | Dashboard regression test |
| 4 | `PluginImpl` device storage | 20 | Watcher config/auth |
| 5 | Code generation + persistence | 21 | Watcher mapping + walker |
| 6 | `enroll` core | 22 | Watcher first-run/sync logic |
| 7 | Device cap + purge | 23 | Watcher recursive events |
| 8 | Revoke + device auth | 24 | `watcher/setup.ps1` |
| 9 | `SyncService.reportAs` | 25 | `config.sample.json` |
| 10 | API actor resolution + device scope | 26 | Version bump + `.gitignore` |
| 11 | API admin-only push/dismiss/revoke | 27 | README |
| 12 | API `enroll` endpoint | 28 | `docs/USAGE.md` |
| 13 | API enroll validation/throttle | 29 | `CHANGELOG.md` |
| 14 | `ScriptSyncCrumbExclusion` | 30 | Build + verify artifacts |
| 15 | API legacy/regression tests | 31 | Manual PowerShell matrix |
| 16 | Dashboard enrollment section | | |

**Important test-environment note:** `GlobalMatrixAuthorizationStrategy` lives in the `matrix-auth` plugin, which is **not** a dependency of this plugin, so the tests use core's `hudson.security.FullControlOnceLoggedInAuthorizationStrategy` together with `r.createDummySecurityRealm()`. Its semantics are equivalent for these tests: only the authenticated `admin` user (the only user created by the dummy realm) receives `Jenkins.ADMINISTER`; anonymous callers receive nothing, so device requests exercise the device path and unauthenticated requests get Jenkins' 403.

---

### Task 1: `SyncDevice` model

**Files:**
- Create: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDevice.java`
- Create: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java`

- [ ] **Step 1: Write the failing test**

Create `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java`:

```java
package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

/**
 * Service-level tests for enrollment codes, device tokens, bounds and revocation.
 */
public class DeviceEnrollmentTest {

    @Rule
    public JenkinsRule r = new JenkinsRule();

    @Test
    public void syncDeviceExposesShortId() {
        SyncDevice device = new SyncDevice();
        device.setId("3f0c2f5e-7f5a-4a3e-9f0e-2b6f3c1d4e5f");
        device.setName("WORKSTATION-01");
        device.setTokenHash("aaaa");
        assertEquals("3f0c2f5e", device.getShortId());
        assertEquals("WORKSTATION-01", device.getName());
        assertFalse(device.isRevoked());
        assertNull(device.getRevokedBy());
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run (after the toolchain snippet above, inside `pipeline-script-sync/`):

```powershell
mvn -B -Dtest=DeviceEnrollmentTest test
```

Expected: `COMPILATION ERROR` containing `cannot find symbol` for `SyncDevice`; build FAILURE.

- [ ] **Step 3: Write `SyncDevice.java`**

Create `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDevice.java`:

```java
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

    public SyncDevice() {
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
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `Tests run: 1, Failures: 0, Errors: 0, Skipped: 0` and `BUILD SUCCESS`.

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDevice.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java
git commit -m "feat: add SyncDevice model for enrolled devices"
```

---

### Task 2: `EnrollmentCode` model

**Files:**
- Create: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/EnrollmentCode.java`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java`

- [ ] **Step 1: Write the failing test**

In `DeviceEnrollmentTest.java`, add imports and this test method (keep the existing test):

```java
import static org.junit.Assert.assertTrue;
```

```java
    @Test
    public void enrollmentCodeTracksExpiryAndConsumption() {
        EnrollmentCode code = new EnrollmentCode();
        code.setCodeHash("bbbb");
        code.setCreatedAt(1000L);
        code.setExpiresAt(901000L);
        code.setCreatedBy("admin");
        code.setConsumedAt(0L);
        assertEquals(901000L, code.getExpiresAt());
        assertEquals(0L, code.getConsumedAt());
        code.setConsumedAt(500L);
        assertTrue(code.getConsumedAt() > 0);
    }
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `COMPILATION ERROR` containing `cannot find symbol` for `EnrollmentCode`.

- [ ] **Step 3: Write `EnrollmentCode.java`**

Create `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/EnrollmentCode.java`:

```java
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

    public EnrollmentCode() {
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
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `Tests run: 2, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/EnrollmentCode.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java
git commit -m "feat: add EnrollmentCode model for one-time codes"
```

---

### Task 3: `SyncActor`

**Files:**
- Create: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncActor.java`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java`

- [ ] **Step 1: Write the failing test**

Add to `DeviceEnrollmentTest.java`:

```java
    @Test
    public void deviceActorReportedByUsesPrefixAndTruncatesTo160() {
        SyncActor admin = SyncActor.admin("alice");
        assertEquals("alice", admin.getReportedBy());
        assertEquals("user=alice", admin.getAuditLabel());
        assertFalse(admin.isDevice());

        StringBuilder longName = new StringBuilder();
        for (int i = 0; i < 128; i++) {
            longName.append('n');
        }
        SyncActor device = SyncActor.device("dev-1", longName.toString());
        assertTrue(device.isDevice());
        assertTrue(device.getReportedBy().startsWith("device:"));
        assertEquals(160, device.getReportedBy().length());
        assertEquals("device:nnnnnnnn", SyncActor.device("dev-2", "nnnnnnnn").getReportedBy());
        assertEquals("device=dev-1 name=" + longName, device.getAuditLabel());
    }
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `COMPILATION ERROR` containing `cannot find symbol` for `SyncActor`.

- [ ] **Step 3: Write `SyncActor.java`**

Create `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncActor.java`:

```java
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
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `Tests run: 3, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncActor.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java
git commit -m "feat: add SyncActor principal for admin and device callers"
```

---

### Task 4: `PluginImpl` device and enrollment-code storage

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/PluginImpl.java`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java`

- [ ] **Step 1: Write the failing tests**

In `DeviceEnrollmentTest.java`, replace the static import block with:

```java
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
```

and add the import `import java.util.List;` after the static imports, then add these tests and helper at the bottom of the class:

```java
    @Test
    public void deviceStoreOrdersActiveFirstThenNewest() {
        PluginImpl store = PluginImpl.get();
        SyncDevice activeOld = newDevice("id-active-old", 100L, false, 0L);
        SyncDevice activeNew = newDevice("id-active-new", 200L, false, 0L);
        SyncDevice revoked = newDevice("id-revoked", 300L, true, 500L);
        store.putDeviceNoSave(activeOld);
        store.putDeviceNoSave(activeNew);
        store.putDeviceNoSave(revoked);

        List<SyncDevice> listed = store.listDevices();
        assertEquals("id-active-new", listed.get(0).getId());
        assertEquals("id-active-old", listed.get(1).getId());
        assertEquals("id-revoked", listed.get(2).getId());
        assertEquals(3, store.deviceCount());
        assertSame(revoked, store.oldestRevokedDevice());
        store.touchDeviceNoSave("id-active-old", 1234L);
        assertEquals(1234L, store.findDevice("id-active-old").getLastUsedAt());
        assertTrue(store.removeDeviceNoSave("id-revoked"));
        assertNull(store.findDevice("id-revoked"));
    }

    @Test
    public void findActiveDeviceByTokenHashIgnoresRevokedAndWrongHashes() {
        PluginImpl store = PluginImpl.get();
        String hashA = SyncService.scriptHash("token-a");
        String hashB = SyncService.scriptHash("token-b");
        SyncDevice active = newDevice("id-active", 100L, false, 0L);
        active.setTokenHash(hashA);
        SyncDevice revoked = newDevice("id-revoked", 200L, true, 250L);
        revoked.setTokenHash(hashB);
        store.putDeviceNoSave(active);
        store.putDeviceNoSave(revoked);

        assertSame(active, store.findActiveDeviceByTokenHash(hashA));
        assertNull(store.findActiveDeviceByTokenHash(hashB));
        assertNull(store.findActiveDeviceByTokenHash("zznothex"));
        assertNull(store.findActiveDeviceByTokenHash(null));
    }

    @Test
    public void enrollmentCodeSlotIsSingleAndReplaceable() {
        PluginImpl store = PluginImpl.get();
        assertNull(store.getEnrollmentCode());
        EnrollmentCode code = new EnrollmentCode();
        code.setCodeHash("cccc");
        store.setEnrollmentCodeNoSave(code);
        assertSame(code, store.getEnrollmentCode());
        store.setEnrollmentCodeNoSave(null);
        assertNull(store.getEnrollmentCode());
    }

    private static SyncDevice newDevice(String id, long createdAt, boolean revoked, long revokedAt) {
        SyncDevice device = new SyncDevice();
        device.setId(id);
        device.setName("device-" + id);
        device.setTokenHash(SyncService.scriptHash(id));
        device.setCreatedAt(createdAt);
        device.setCreatedBy("admin");
        device.setRevoked(revoked);
        device.setRevokedAt(revokedAt);
        device.setRevokedBy(revoked ? "admin" : "");
        return device;
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `COMPILATION ERROR` with `cannot find symbol` for `putDeviceNoSave`, `listDevices`, `deviceCount`, `oldestRevokedDevice`, `findDevice`, `touchDeviceNoSave`, `removeDeviceNoSave`, `findActiveDeviceByTokenHash`, `getEnrollmentCode`, `setEnrollmentCodeNoSave`.

- [ ] **Step 3: Modify `PluginImpl.java`**

(a) Add the import `import java.security.MessageDigest;` after `import java.util.logging.Logger;` (order does not matter; add `import java.security.MessageDigest;` above the `java.util` imports).

(b) Replace:

```java
    private Map<String, PendingChange> changes = new LinkedHashMap<>();
```

with:

```java
    private Map<String, PendingChange> changes = new LinkedHashMap<>();
    /** Enrolled devices, capped at 100 including revoked entries. */
    private List<SyncDevice> devices = new ArrayList<>();
    /** The single active or last-used enrollment code, hash-only. */
    private EnrollmentCode enrollmentCode;
```

(c) Replace:

```java
    @Override
    public void start() throws Exception {
        load();
        LOGGER.info(() -> "Pipeline Script Sync loaded with " + changes.size() + " tracked change(s)");
    }

    @Override
    public void load() throws java.io.IOException {
        super.load();
        if (changes == null) {
            changes = new LinkedHashMap<>();
        }
    }
```

with:

```java
    @Override
    public void start() throws Exception {
        load();
        clearStaleEnrollmentCode();
        LOGGER.info(() -> "Pipeline Script Sync loaded with " + changes.size() + " tracked change(s) and "
                + devices.size() + " device(s)");
    }

    @Override
    public void load() throws java.io.IOException {
        super.load();
        if (changes == null) {
            changes = new LinkedHashMap<>();
        }
        if (devices == null) {
            devices = new ArrayList<>();
        }
    }

    /**
     * Clears a consumed or expired enrollment code on startup and persists the
     * removal. An unexpired active code is retained across restarts.
     */
    private synchronized void clearStaleEnrollmentCode() {
        EnrollmentCode code = enrollmentCode;
        if (code == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (code.getConsumedAt() > 0 || code.getExpiresAt() <= now) {
            enrollmentCode = null;
            try {
                save();
            } catch (java.io.IOException e) {
                LOGGER.warning(() -> "Script Sync: failed to clear stale enrollment code: " + e.getMessage());
            }
        }
    }
```

(d) Add the device helpers immediately before `public static boolean isActionable(PendingChange c) {`:

```java
    /** Immutable snapshot of all devices: active first, then newest first. */
    public synchronized List<SyncDevice> listDevices() {
        List<SyncDevice> result = new ArrayList<>(devices);
        result.sort((a, b) -> {
            int revokedA = a.isRevoked() ? 1 : 0;
            int revokedB = b.isRevoked() ? 1 : 0;
            if (revokedA != revokedB) {
                return Integer.compare(revokedA, revokedB);
            }
            return Long.compare(b.getCreatedAt(), a.getCreatedAt());
        });
        return Collections.unmodifiableList(result);
    }

    public synchronized SyncDevice findDevice(String id) {
        if (id == null) {
            return null;
        }
        for (SyncDevice device : devices) {
            if (id.equals(device.getId())) {
                return device;
            }
        }
        return null;
    }

    /**
     * Finds an active device whose token hash equals {@code hash}. Iterates the
     * device list and compares decoded hash bytes with
     * {@link MessageDigest#isEqual(byte[], byte[])} so lookup time does not
     * depend on a map bucket or on where a mismatch occurs.
     */
    public synchronized SyncDevice findActiveDeviceByTokenHash(String hash) {
        byte[] expected = SyncAuthService.decodeHex(hash);
        if (expected == null) {
            return null;
        }
        for (SyncDevice device : devices) {
            if (device.isRevoked()) {
                continue;
            }
            byte[] candidate = SyncAuthService.decodeHex(device.getTokenHash());
            if (candidate != null && MessageDigest.isEqual(expected, candidate)) {
                return device;
            }
        }
        return null;
    }

    /** Adds a device or replaces the device with the same id; memory only. */
    public synchronized void putDeviceNoSave(SyncDevice device) {
        for (int i = 0; i < devices.size(); i++) {
            if (devices.get(i).getId().equals(device.getId())) {
                devices.set(i, device);
                return;
            }
        }
        devices.add(device);
    }

    public synchronized boolean removeDeviceNoSave(String id) {
        if (id == null) {
            return false;
        }
        return devices.removeIf(device -> id.equals(device.getId()));
    }

    public synchronized EnrollmentCode getEnrollmentCode() {
        return enrollmentCode;
    }

    public synchronized void setEnrollmentCodeNoSave(EnrollmentCode code) {
        this.enrollmentCode = code;
    }

    public synchronized void touchDeviceNoSave(String id, long now) {
        SyncDevice device = findDevice(id);
        if (device != null) {
            device.setLastUsedAt(now);
        }
    }

    public synchronized int deviceCount() {
        return devices.size();
    }

    /** Oldest revoked device by revocation time, then creation time; null if none. */
    public synchronized SyncDevice oldestRevokedDevice() {
        SyncDevice oldest = null;
        for (SyncDevice device : devices) {
            if (!device.isRevoked()) {
                continue;
            }
            if (oldest == null
                    || device.getRevokedAt() < oldest.getRevokedAt()
                    || (device.getRevokedAt() == oldest.getRevokedAt()
                        && device.getCreatedAt() < oldest.getCreatedAt())) {
                oldest = device;
            }
        }
        return oldest;
    }

```

- [ ] **Step 4: Run the tests to verify they pass**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `Tests run: 6, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`. If compilation complains that `SyncAuthService.decodeHex` is missing, continue to Task 5 (it adds `SyncAuthService`), then re-run this test command and confirm it passes before committing both tasks together.

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/PluginImpl.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java
git commit -m "feat: persist devices and enrollment code in plugin XML"
```

> **Note:** `PluginImpl.findActiveDeviceByTokenHash` calls `SyncAuthService.decodeHex`, which is introduced in Task 5. Commit Task 4 and Task 5 together if splitting them does not compile; run `mvn -B -Dtest=DeviceEnrollmentTest test` after Task 5 and expect all 6 tests passing.

---

### Task 5: `SyncAuthService` code generation and persistence

**Files:**
- Create: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java`

- [ ] **Step 1: Write the failing tests**

In `DeviceEnrollmentTest.java`, add `import net.sf.json.JSONObject;` after `import java.util.List;`, add `import org.junit.Before;` before `import org.junit.Rule;`, and add these members:

```java
    @Before
    public void resetStaticState() {
        SyncAuthService.resetForTests();
    }

    @Test
    public void generatedCodeIsCrockfordBase32InEightGroups() {
        JSONObject result = SyncAuthService.createEnrollmentCode("admin");
        assertEquals("OK", result.getString("status"));
        String display = result.getString("code");
        assertTrue(display, display.matches("[0-9A-HJKMNP-TV-Z]{4}(-[0-9A-HJKMNP-TV-Z]{4}){7}"));
        assertEquals(39, display.length());
        String canonical = display.replace("-", "");
        assertEquals(32, canonical.length());

        EnrollmentCode stored = PluginImpl.get().getEnrollmentCode();
        assertNotNull(stored);
        assertEquals(SyncAuthService.sha256Hex(canonical), stored.getCodeHash());
        assertEquals(64, stored.getCodeHash().length());
        assertEquals("admin", stored.getCreatedBy());
        assertEquals(0L, stored.getConsumedAt());
        assertEquals(SyncAuthService.ENROLLMENT_TTL_MS, stored.getExpiresAt() - stored.getCreatedAt());
        assertFalse(display.equals(stored.getCodeHash()));
    }

    @Test
    public void codesAreNormalizedByRemovingDashesWhitespaceAndUppercasing() {
        assertEquals("7K3M9Q2X4B8F6H1J5N0P2R7T8V3W6Y4Z",
                SyncAuthService.normalizeCode(" 7k3m-9q2x 4b8f-6h1j-5n0p-2r7t-8v3w-6y4z "));
        assertEquals("", SyncAuthService.normalizeCode(null));
        assertEquals(64, SyncAuthService.sha256Hex("abc").length());
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `COMPILATION ERROR` with `cannot find symbol` for `SyncAuthService`.

- [ ] **Step 3: Write `SyncAuthService.java`**

Create `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java`:

```java
package io.jenkins.plugins.pipelinesync;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import net.sf.json.JSONObject;

/**
 * Enrollment code generation, device enrollment, device authentication,
 * revocation, throttling and cleanup. Only SHA-256 hashes of codes and tokens
 * are persisted; raw values exist only in memory and API responses.
 */
public final class SyncAuthService {

    private static final Logger LOGGER = Logger.getLogger(SyncAuthService.class.getName());

    /** Maximum enrolled devices kept in the XML, including revoked entries. */
    public static final int MAX_DEVICES = 100;
    /** Maximum stored device name length. */
    public static final int MAX_DEVICE_NAME_LENGTH = 128;
    /** Enrollment code lifetime: 15 minutes. */
    public static final long ENROLLMENT_TTL_MS = 900_000L;
    /** Failed enrollment attempts allowed per window. */
    public static final int MAX_ENROLLMENT_FAILURES = 10;
    /** Sliding window for the failed-enrollment throttle. */
    public static final long FAILED_ENROLLMENT_WINDOW_MS = 60_000L;
    /** Minimum interval between persisted lastUsedAt updates per device. */
    public static final long LAST_USED_SAVE_INTERVAL_MS = 300_000L;
    /** Device token entropy: 32 bytes = 256 bits. */
    public static final int TOKEN_BYTES = 32;
    /** Enrollment code entropy: 20 bytes = 160 bits. */
    public static final int CODE_BYTES = 20;
    /** Rejects oversized token headers before hashing. */
    public static final int MAX_TOKEN_HEADER_LENGTH = 128;

    /** HTTP header carrying the device token. */
    public static final String TOKEN_HEADER = "X-Script-Sync-Token";
    /** Raw device token prefix. */
    public static final String TOKEN_PREFIX = "pss_";
    /** Canonical 32-character Crockford Base32 code (no I, L, O, U). */
    static final Pattern CODE_PATTERN = Pattern.compile("^[0-9A-HJKMNP-TV-Z]{32}$");

    private static final char[] CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Guards multi-step device and enrollment-code mutations and store saves. */
    static final Object DEVICE_LOCK = new Object();

    private static final Deque<Long> FAILURES = new ArrayDeque<>();
    private static final Map<String, Long> LAST_USED_PERSISTED = new ConcurrentHashMap<>();

    private SyncAuthService() {
    }

    /** Resets in-memory static state; package-private for tests. */
    static void resetForTests() {
        synchronized (DEVICE_LOCK) {
            LAST_USED_PERSISTED.clear();
        }
    }

    /** Lowercase hex SHA-256 over UTF-8 bytes, matching SyncService.scriptHash. */
    public static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** Decodes a hex string to bytes, or returns null when malformed. */
    static byte[] decodeHex(String hex) {
        if (hex == null || (hex.length() & 1) != 0) {
            return null;
        }
        int n = hex.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /** Trims, removes dashes and whitespace, and uppercases an enrollment code. */
    static String normalizeCode(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '-' || Character.isWhitespace(c)) {
                continue;
            }
            sb.append(c);
        }
        return sb.toString().toUpperCase(Locale.ROOT);
    }

    /** Formats a canonical 32-character code as eight groups of four. */
    static String formatCode(String canonical) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < canonical.length(); i++) {
            if (i > 0 && i % 4 == 0) {
                sb.append('-');
            }
            sb.append(canonical.charAt(i));
        }
        return sb.toString();
    }

    /** 20 SecureRandom bytes encoded as 32 Crockford Base32 characters. */
    private static String generateCode() {
        byte[] bytes = new byte[CODE_BYTES];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder();
        int buffer = 0;
        int bitsLeft = 0;
        for (byte b : bytes) {
            buffer = (buffer << 8) | (b & 0xFF);
            bitsLeft += 8;
            while (bitsLeft >= 5) {
                bitsLeft -= 5;
                sb.append(CROCKFORD[(buffer >> bitsLeft) & 0x1F]);
            }
        }
        if (bitsLeft > 0) {
            sb.append(CROCKFORD[(buffer << (5 - bitsLeft)) & 0x1F]);
        }
        return sb.toString();
    }

    /**
     * Generates and persists a new enrollment code, replacing any previous one.
     *
     * @return {@code {"status":"OK","code":"XXXX-XXXX-...","expiresAt":<millis>}}
     *         or {@code {"status":"ERROR","message":"..."}}. The raw code is
     *         returned here only and is never stored or logged.
     */
    public static JSONObject createEnrollmentCode(String adminId) {
        return createEnrollmentCode(adminId, System.currentTimeMillis(), ENROLLMENT_TTL_MS);
    }

    /** Test-friendly overload accepting the creation time and lifetime. */
    static JSONObject createEnrollmentCode(String adminId, long now, long ttlMs) {
        String canonical = generateCode();
        EnrollmentCode code = new EnrollmentCode();
        code.setCodeHash(sha256Hex(canonical));
        code.setCreatedAt(now);
        code.setExpiresAt(now + ttlMs);
        code.setCreatedBy(adminId == null ? "" : adminId);
        code.setConsumedAt(0L);
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return new JSONObject().element("status", "ERROR").element("message", "plugin not ready");
        }
        synchronized (DEVICE_LOCK) {
            EnrollmentCode previous = store.getEnrollmentCode();
            store.setEnrollmentCodeNoSave(code);
            try {
                store.save();
            } catch (IOException e) {
                store.setEnrollmentCodeNoSave(previous);
                return new JSONObject().element("status", "ERROR")
                        .element("message", "failed to persist enrollment code: " + e.getMessage());
            }
        }
        LOGGER.info(() -> "Script Sync: user=" + adminId + " generated an enrollment code expiring at "
                + code.getExpiresAt());
        return new JSONObject().element("status", "OK").element("code", formatCode(canonical))
                .element("expiresAt", code.getExpiresAt());
    }
}
```

- [ ] **Step 4: Run the tests to verify they pass**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `Tests run: 8, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`. (Includes the 3 tests from Task 4.)

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/PluginImpl.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java
git commit -m "feat: generate hash-only one-time enrollment codes"
```

---

### Task 6: `enroll` core (one-time, expiry, hash-only storage, name validation)

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java`

- [ ] **Step 1: Write the failing tests**

In `DeviceEnrollmentTest.java`, add imports after `import java.util.List;`:

```java
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
```

and add these tests plus helper at the bottom of the class:

```java
    @Test
    public void enrollmentCodeIsOneTime() {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JSONObject first = SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1");
        assertEquals("ENROLLED", first.getString("status"));
        String token = first.getString("token");
        assertTrue(token.startsWith("pss_"));
        assertEquals(47, token.length());
        assertNotNull(first.getString("deviceId"));
        assertEquals("WORKSTATION-01", first.getString("deviceName"));
        assertTrue(first.getLong("createdAt") > 0);

        SyncDevice stored = PluginImpl.get().findDevice(first.getString("deviceId"));
        assertNotNull(stored);
        assertEquals(SyncAuthService.sha256Hex(token), stored.getTokenHash());
        assertEquals("admin", stored.getCreatedBy());
        assertFalse(stored.isRevoked());

        JSONObject second = SyncAuthService.enroll(code, "WORKSTATION-02", "127.0.0.1");
        assertEquals("INVALID_CODE", second.getString("status"));
        assertEquals(1, PluginImpl.get().deviceCount());
    }

    @Test
    public void expiredCodeIsRejected() {
        String code = SyncAuthService.createEnrollmentCode("admin", System.currentTimeMillis() - 60_000L, 1_000L)
                .getString("code");
        JSONObject result = SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1");
        assertEquals("INVALID_CODE", result.getString("status"));
        assertEquals(0, PluginImpl.get().deviceCount());
    }

    @Test
    public void newCodeInvalidatesPreviousCode() {
        String codeA = SyncAuthService.createEnrollmentCode("admin").getString("code");
        String codeB = SyncAuthService.createEnrollmentCode("admin").getString("code");
        assertFalse(codeA.equals(codeB));
        assertEquals("INVALID_CODE", SyncAuthService.enroll(codeA, "DEV-A", "127.0.0.1").getString("status"));
        assertEquals("ENROLLED", SyncAuthService.enroll(codeB, "DEV-B", "127.0.0.1").getString("status"));
    }

    @Test
    public void rawTokenAndCodeAreNotPersisted() throws Exception {
        String display = SyncAuthService.createEnrollmentCode("admin").getString("code");
        String canonical = display.replace("-", "");
        JSONObject result = SyncAuthService.enroll(display, "WORKSTATION-01", "127.0.0.1");
        assertEquals("ENROLLED", result.getString("status"));
        String rawToken = result.getString("token");
        PluginImpl store = PluginImpl.get();
        store.save();

        File xmlFile = new File(r.jenkins.getRootDir(), "plugins/pipeline-script-sync.xml");
        assertTrue("plugin XML must exist", xmlFile.isFile());
        String xml = new String(Files.readAllBytes(xmlFile.toPath()), StandardCharsets.UTF_8);
        assertFalse(xml.contains(rawToken));
        assertFalse(xml.contains(display));
        assertFalse(xml.contains(canonical));
        assertTrue(xml.contains(store.findDevice(result.getString("deviceId")).getTokenHash()));
        assertTrue(xml.contains(SyncAuthService.sha256Hex(canonical)));
    }

    @Test
    public void deviceNameValidation() {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        assertEquals("BAD_REQUEST", SyncAuthService.enroll(code, "   ", "127.0.0.1").getString("status"));
        assertEquals("BAD_REQUEST", SyncAuthService.enroll(code, repeat('n', 129), "127.0.0.1").getString("status"));
        assertEquals("BAD_REQUEST",
                SyncAuthService.enroll(code, "bad\u0007name", "127.0.0.1").getString("status"));
        assertEquals("BAD_REQUEST", SyncAuthService.enroll("short", "DEV", "127.0.0.1").getString("status"));
        // Malformed values and bad names must neither consume the code nor count as failures.
        JSONObject ok = SyncAuthService.enroll(code, "Máy-Ω", "127.0.0.1");
        assertEquals("ENROLLED", ok.getString("status"));
        assertEquals("Máy-Ω", ok.getString("deviceName"));

        String code2 = SyncAuthService.createEnrollmentCode("admin").getString("code");
        assertEquals("BAD_REQUEST", SyncAuthService.enroll(code2, repeat('n', 129), "127.0.0.1").getString("status"));
        assertEquals("ENROLLED", SyncAuthService.enroll(code2, "ok", "127.0.0.1").getString("status"));
    }

    private static String repeat(char c, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append(c);
        }
        return sb.toString();
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `COMPILATION ERROR` with `cannot find symbol` for `SyncAuthService.enroll`.

- [ ] **Step 3: Add `enroll` to `SyncAuthService.java`**

Insert the following methods immediately before the final closing brace of `SyncAuthService`:

```java
    /** Validates a trimmed device name. Returns an error message or null. */
    static String validateDeviceName(String name) {
        if (name == null || name.isEmpty()) {
            return "deviceName is required";
        }
        if (name.length() > MAX_DEVICE_NAME_LENGTH) {
            return "deviceName exceeds " + MAX_DEVICE_NAME_LENGTH + " characters";
        }
        for (int i = 0; i < name.length(); i++) {
            if (Character.isISOControl(name.charAt(i))) {
                return "deviceName must not contain control characters";
            }
        }
        return null;
    }

    private static boolean constantTimeEqualsHex(String a, String b) {
        byte[] left = decodeHex(a);
        byte[] right = decodeHex(b);
        return left != null && right != null && MessageDigest.isEqual(left, right);
    }

    /** 32 SecureRandom bytes as URL-safe Base64 without padding, prefixed pss_. */
    private static String generateToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Exchanges a one-time enrollment code for a per-device token. Structurally
     * invalid input returns BAD_REQUEST without consuming the code. An invalid,
     * expired, consumed or mismatching code returns INVALID_CODE with a uniform
     * message.
     */
    public static JSONObject enroll(String rawCode, String rawDeviceName, String remoteAddress) {
        String canonical = normalizeCode(rawCode);
        if (!CODE_PATTERN.matcher(canonical).matches()) {
            return badRequest("code must be 32 Crockford Base32 characters separated by dashes");
        }
        String deviceName = rawDeviceName == null ? "" : rawDeviceName.trim();
        String nameError = validateDeviceName(deviceName);
        if (nameError != null) {
            return badRequest(nameError);
        }
        String codeHash = sha256Hex(canonical);
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return error("plugin not ready");
        }
        synchronized (DEVICE_LOCK) {
            EnrollmentCode stored = store.getEnrollmentCode();
            long now = System.currentTimeMillis();
            boolean matches = stored != null
                    && stored.getConsumedAt() == 0
                    && stored.getExpiresAt() > now
                    && constantTimeEqualsHex(codeHash, stored.getCodeHash());
            if (!matches) {
                return new JSONObject().element("status", "INVALID_CODE")
                        .element("message", "enrollment code is invalid, expired, or already used");
            }
            String token = generateToken();
            SyncDevice device = new SyncDevice();
            device.setId(java.util.UUID.randomUUID().toString());
            device.setName(deviceName);
            device.setTokenHash(sha256Hex(token));
            device.setCreatedAt(now);
            device.setCreatedBy(stored.getCreatedBy());
            device.setRevoked(false);
            device.setRevokedAt(0L);
            device.setRevokedBy("");
            device.setLastUsedAt(0L);
            store.putDeviceNoSave(device);
            long previousConsumedAt = stored.getConsumedAt();
            stored.setConsumedAt(now);
            try {
                store.save();
            } catch (IOException e) {
                store.removeDeviceNoSave(device.getId());
                stored.setConsumedAt(previousConsumedAt);
                return error("failed to persist enrollment: " + e.getMessage());
            }
            LOGGER.info(() -> "Script Sync: device enrolled id=" + device.getId() + " name=" + device.getName()
                    + " createdBy=" + stored.getCreatedBy() + " remote="
                    + (remoteAddress == null ? "" : remoteAddress));
            return new JSONObject().element("status", "ENROLLED")
                    .element("deviceId", device.getId())
                    .element("deviceName", device.getName())
                    .element("token", token)
                    .element("createdAt", device.getCreatedAt());
        }
    }

    private static JSONObject badRequest(String message) {
        return new JSONObject().element("status", "BAD_REQUEST").element("message", message);
    }

    private static JSONObject error(String message) {
        return new JSONObject().element("status", "ERROR").element("message", message);
    }
```

- [ ] **Step 4: Run the tests to verify they pass**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `Tests run: 13, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java
git commit -m "feat: enroll devices with one-time codes and hashed tokens"
```

---

### Task 7: Device cap (100) with oldest-revoked purge

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java`

- [ ] **Step 1: Write the failing tests**

Add to `DeviceEnrollmentTest.java`:

```java
    @Test
    public void deviceLimitPurgesOldestRevokedDevice() {
        PluginImpl store = PluginImpl.get();
        SyncDevice oldestRevoked = newDevice("id-o", 1L, true, 10L);
        store.putDeviceNoSave(oldestRevoked);
        for (int i = 1; i < SyncAuthService.MAX_DEVICES; i++) {
            store.putDeviceNoSave(newDevice("id-a" + i, 100L + i, false, 0L));
        }
        assertEquals(SyncAuthService.MAX_DEVICES, store.deviceCount());

        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JSONObject result = SyncAuthService.enroll(code, "NEW-DEVICE", "127.0.0.1");
        assertEquals("ENROLLED", result.getString("status"));
        assertEquals(SyncAuthService.MAX_DEVICES, store.deviceCount());
        assertNull(store.findDevice("id-o"));
        assertNotNull(store.findDevice(result.getString("deviceId")));
    }

    @Test
    public void deviceLimitRejectsWhenAllDevicesAreActive() {
        PluginImpl store = PluginImpl.get();
        for (int i = 0; i < SyncAuthService.MAX_DEVICES; i++) {
            store.putDeviceNoSave(newDevice("id-a" + i, 100L + i, false, 0L));
        }
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JSONObject result = SyncAuthService.enroll(code, "NEW-DEVICE", "127.0.0.1");
        assertEquals("DEVICE_LIMIT_REACHED", result.getString("status"));
        assertEquals(SyncAuthService.MAX_DEVICES, store.deviceCount());
        assertEquals(0L, store.getEnrollmentCode().getConsumedAt());
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: FAIL with `expected:<ENROLLED> but was:<...>` / `expected:<DEVICE_LIMIT_REACHED> but was:<ENROLLED>` (Tests run: 15, Failures: 2).

- [ ] **Step 3: Add cap handling to `enroll`**

In `SyncAuthService.enroll`, replace:

```java
            String token = generateToken();
```

with:

```java
            SyncDevice purged = null;
            if (store.deviceCount() >= MAX_DEVICES) {
                SyncDevice oldest = store.oldestRevokedDevice();
                if (oldest == null) {
                    return new JSONObject().element("status", "DEVICE_LIMIT_REACHED")
                            .element("message", "device limit reached (" + MAX_DEVICES
                                    + "); revoke unused devices first");
                }
                store.removeDeviceNoSave(oldest.getId());
                purged = oldest;
            }
            String token = generateToken();
```

and replace:

```java
            } catch (IOException e) {
                store.removeDeviceNoSave(device.getId());
                stored.setConsumedAt(previousConsumedAt);
                return error("failed to persist enrollment: " + e.getMessage());
            }
```

with:

```java
            } catch (IOException e) {
                store.removeDeviceNoSave(device.getId());
                stored.setConsumedAt(previousConsumedAt);
                if (purged != null) {
                    store.putDeviceNoSave(purged);
                }
                return error("failed to persist enrollment: " + e.getMessage());
            }
```

- [ ] **Step 4: Run the tests to verify they pass**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `Tests run: 15, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java
git commit -m "feat: cap enrolled devices at 100 and purge oldest revoked device"
```

---

### Task 8: Device authentication and revocation

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java`

- [ ] **Step 1: Write the failing tests**

Add to `DeviceEnrollmentTest.java`:

```java
    @Test
    public void revokeBlocksImmediately() {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JSONObject enrolled = SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1");
        String deviceId = enrolled.getString("deviceId");
        String token = enrolled.getString("token");

        SyncActor actor = SyncAuthService.authenticate(token);
        assertNotNull(actor);
        assertTrue(actor.isDevice());
        assertEquals(deviceId, actor.getDeviceId());

        JSONObject revoked = SyncAuthService.revoke(deviceId, "admin");
        assertEquals("REVOKED", revoked.getString("status"));
        assertEquals(deviceId, revoked.getString("deviceId"));
        assertFalse(revoked.getBoolean("alreadyRevoked"));

        assertNull(SyncAuthService.authenticate(token));
        SyncDevice device = PluginImpl.get().findDevice(deviceId);
        assertTrue(device.isRevoked());
        assertTrue(device.getRevokedAt() > 0);
        assertEquals("admin", device.getRevokedBy());

        JSONObject again = SyncAuthService.revoke(deviceId, "admin");
        assertEquals("REVOKED", again.getString("status"));
        assertTrue(again.getBoolean("alreadyRevoked"));
        assertEquals(device.getRevokedAt(), PluginImpl.get().findDevice(deviceId).getRevokedAt());

        assertEquals("DEVICE_NOT_FOUND", SyncAuthService.revoke("missing-id", "admin").getString("status"));
        assertEquals("BAD_REQUEST", SyncAuthService.revoke("  ", "admin").getString("status"));
    }

    @Test
    public void lastUsedAtUpdatesInMemory() {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JSONObject enrolled = SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1");
        assertEquals(0L, PluginImpl.get().findDevice(enrolled.getString("deviceId")).getLastUsedAt());

        assertNotNull(SyncAuthService.authenticate(enrolled.getString("token")));
        assertTrue(PluginImpl.get().findDevice(enrolled.getString("deviceId")).getLastUsedAt() > 0);

        assertNull(SyncAuthService.authenticate(null));
        assertNull(SyncAuthService.authenticate("pss_does-not-exist"));
        assertNull(SyncAuthService.authenticate("pss_" + repeat('A', 200)));
        assertNull(SyncAuthService.authenticate("not-a-device-token"));
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `COMPILATION ERROR` with `cannot find symbol` for `authenticate` and `revoke`.

- [ ] **Step 3: Add authentication and revocation to `SyncAuthService.java`**

Insert immediately before the final closing brace of `SyncAuthService`:

```java
    /**
     * Authenticates a raw device token against active devices. Returns the
     * device actor or null. Updates lastUsedAt in memory and persists it at most
     * once per five minutes per device; a persistence failure is logged and does
     * not reject the request.
     */
    public static SyncActor authenticate(String rawToken) {
        if (rawToken == null) {
            return null;
        }
        String token = rawToken.trim();
        if (token.isEmpty() || token.length() > MAX_TOKEN_HEADER_LENGTH || !token.startsWith(TOKEN_PREFIX)) {
            return null;
        }
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return null;
        }
        String hash = sha256Hex(token);
        synchronized (DEVICE_LOCK) {
            SyncDevice device = store.findActiveDeviceByTokenHash(hash);
            if (device == null) {
                return null;
            }
            long now = System.currentTimeMillis();
            device.setLastUsedAt(now);
            Long lastPersisted = LAST_USED_PERSISTED.get(device.getId());
            if (lastPersisted == null || now - lastPersisted >= LAST_USED_SAVE_INTERVAL_MS) {
                LAST_USED_PERSISTED.put(device.getId(), now);
                try {
                    store.save();
                } catch (IOException e) {
                    LOGGER.warning(() -> "Script Sync: failed to persist lastUsedAt for device "
                            + device.getId() + ": " + e.getMessage());
                }
            }
            return SyncActor.device(device.getId(), device.getName());
        }
    }

    /** Caller must hold {@link #DEVICE_LOCK}. */
    static boolean isDeviceActiveLocked(String deviceId) {
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return false;
        }
        SyncDevice device = store.findDevice(deviceId);
        return device != null && !device.isRevoked();
    }

    /** Re-checks that a device exists and is not revoked under DEVICE_LOCK. */
    public static boolean isDeviceActive(String deviceId) {
        synchronized (DEVICE_LOCK) {
            return isDeviceActiveLocked(deviceId);
        }
    }

    /**
     * Revokes a device. Idempotent for already-revoked devices (no timestamp
     * change). On persistence failure restores the previous values in memory
     * and writes no audit line.
     */
    public static JSONObject revoke(String deviceId, String adminId) {
        if (deviceId == null || deviceId.trim().isEmpty()) {
            return badRequest("deviceId is required");
        }
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return error("plugin not ready");
        }
        String id = deviceId.trim();
        synchronized (DEVICE_LOCK) {
            SyncDevice device = store.findDevice(id);
            if (device == null) {
                return new JSONObject().element("status", "DEVICE_NOT_FOUND")
                        .element("message", "unknown device id " + id);
            }
            if (device.isRevoked()) {
                return new JSONObject().element("status", "REVOKED").element("deviceId", id)
                        .element("alreadyRevoked", true);
            }
            long now = System.currentTimeMillis();
            long previousRevokedAt = device.getRevokedAt();
            String previousRevokedBy = device.getRevokedBy();
            device.setRevoked(true);
            device.setRevokedAt(now);
            device.setRevokedBy(adminId == null ? "" : adminId);
            try {
                store.save();
            } catch (IOException e) {
                device.setRevoked(false);
                device.setRevokedAt(previousRevokedAt);
                device.setRevokedBy(previousRevokedBy);
                return error("failed to persist revocation: " + e.getMessage());
            }
            LOGGER.info(() -> "Script Sync: user=" + adminId + " revoked device id=" + device.getId()
                    + " name=" + device.getName());
            return new JSONObject().element("status", "REVOKED").element("deviceId", id)
                    .element("alreadyRevoked", false);
        }
    }
```

- [ ] **Step 4: Run the tests to verify they pass**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `Tests run: 17, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java
git commit -m "feat: authenticate device tokens and revoke devices"
```

---

### Task 9: `SyncService.reportAs` actor-aware reporting

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncService.java`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java`

- [ ] **Step 1: Write the failing test**

In `DeviceEnrollmentTest.java`, add these imports after `import java.util.List;`:

```java
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
```

and add this test:

```java
    @Test
    public void deviceReportUsesDevicePrefixAndKeepsAdminWrapper() throws Exception {
        String initial = "pipeline {\n  agent any\n  stages {\n    stage('a') {\n      steps {\n"
                + "        echo 'v1'\n      }\n    }\n  }\n}\n";
        String updated = initial.replace("v1", "v2");
        WorkflowJob job = r.createProject(WorkflowJob.class, "demo-device");
        job.setDefinition(new CpsFlowDefinition(initial, true));
        job.save();

        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JSONObject enrolled = SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1");
        SyncActor device = SyncAuthService.authenticate(enrolled.getString("token"));
        assertNotNull(device);

        JSONObject reported = SyncService.reportAs(device, "demo-device", updated,
                "C:/local/demo-device.groovy", "note");
        assertEquals("REPORTED", reported.getString("status"));
        PendingChange change = PluginImpl.get().get(reported.getString("id"));
        assertEquals("device:WORKSTATION-01", change.getReportedBy());

        // The public five-argument method stays an admin-only wrapper.
        JSONObject adminReported = SyncService.report("demo-device", updated.replace("v2", "v3"),
                "C:/local/demo-device.groovy", null, "tester");
        assertEquals("REPORTED", adminReported.getString("status"));
        assertEquals("tester", PluginImpl.get().get(adminReported.getString("id")).getReportedBy());
    }
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `COMPILATION ERROR` with `cannot find symbol` for `SyncService.reportAs`.

- [ ] **Step 3: Refactor `SyncService.report`**

In `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncService.java`, replace the **entire existing `report` method** (from its Javadoc `/** Records a local change for review...` through the closing `}` of the method, ending with the `element("unifiedDiff", diff);` return) with:

```java
    /**
     * Admin-only wrapper kept for existing callers and tests.
     */
    public static JSONObject report(String jobFullName, String proposedScript, String localPath,
                                    String note, String reporterId) {
        checkAdminPermission();
        return reportAs(SyncActor.admin(reporterId), jobFullName, proposedScript, localPath, note);
    }

    /**
     * Records a local change for review for an already authenticated actor.
     * Idempotent: re-reporting an identical proposed script refreshes the
     * existing entry instead of duplicating it. For device actors, revocation
     * is re-checked under {@link SyncAuthService#DEVICE_LOCK} while
     * {@link #MUTATION_LOCK} is held, immediately before {@code store.save()}.
     * Revocation only takes DEVICE_LOCK, so this lock order cannot deadlock.
     */
    static JSONObject reportAs(SyncActor actor, String jobFullName, String proposedScript,
                               String localPath, String note) {
        JSONObject invalid = validateJobAndScript(jobFullName, proposedScript);
        if (invalid != null) {
            return invalid;
        }
        synchronized (MUTATION_LOCK) {
            if (actor.isDevice()) {
                synchronized (SyncAuthService.DEVICE_LOCK) {
                    if (!SyncAuthService.isDeviceActiveLocked(actor.getDeviceId())) {
                        return new JSONObject().element("status", "UNAUTHORIZED")
                                .element("message", "device is no longer active");
                    }
                    return reportLocked(actor, jobFullName, proposedScript, localPath, note);
                }
            }
            return reportLocked(actor, jobFullName, proposedScript, localPath, note);
        }
    }

    /** Report body. Caller holds MUTATION_LOCK (and DEVICE_LOCK for devices). */
    private static JSONObject reportLocked(SyncActor actor, String jobFullName, String proposedScript,
                                           String localPath, String note) {
        String reporterId = actor.getReportedBy();
        JSONObject result = new JSONObject();
        WorkflowJob job = findJob(jobFullName);
        if (job == null) {
            return result.element("status", "JOB_NOT_FOUND")
                    .element("message", "no pipeline job named " + jobFullName);
        }
        String current = currentScript(job);
        if (current == null) {
            return result.element("status", "UNSUPPORTED")
                    .element("message", "job script is not inline (definitionType=" + definitionType(job) + ")");
        }
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return result.element("status", "ERROR").element("message", "plugin not ready");
        }
        String currentHash = scriptHash(current);
        String proposedHash = scriptHash(proposedScript);
        if (currentHash.equals(proposedHash)) {
            boolean modified = false;
            for (PendingChange c : store.listForJob(job.getFullName())) {
                if (PluginImpl.isActionable(c) && proposedHash.equals(c.getProposedHash())) {
                    markTerminal(c, ChangeStatus.APPLIED);
                    store.putNoSave(c);
                    modified = true;
                }
            }
            if (modified) {
                try {
                    store.save();
                } catch (IOException e) {
                    return result.element("status", "ERROR")
                            .element("message", "failed to persist state: " + e.getMessage());
                }
            }
            return result.element("status", "UNCHANGED").element("jobFullName", job.getFullName());
        }
        PendingChange change = null;
        for (PendingChange c : store.listForJob(job.getFullName())) {
            if (PluginImpl.isActionable(c) && proposedHash.equals(c.getProposedHash())) {
                change = c;
                break;
            }
        }
        boolean created = change == null;
        boolean rebased = false;
        store.pruneOldEntries(TERMINAL_RETENTION_MS);
        store.trimTerminalToSize(MAX_TRACKED_CHANGES - (created ? 1 : 0));
        if (created) {
            if (store.size() >= MAX_TRACKED_CHANGES) {
                return result.element("status", "LIMIT_REACHED")
                        .element("message", "too many tracked changes (limit " + MAX_TRACKED_CHANGES
                                + "); resolve or dismiss pending changes first");
            }
            long addedChars = (long) current.length() + (long) proposedScript.length();
            if (store.totalScriptChars() + addedChars > MAX_TOTAL_SCRIPT_CHARS) {
                return result.element("status", "TOO_LARGE")
                        .element("message", "stored script snapshots exceed the plugin storage limit");
            }
            change = new PendingChange(job.getFullName(), truncate(localPath, MAX_LOCAL_PATH_LENGTH),
                    currentHash, proposedHash, current, proposedScript, reporterId,
                    truncate(note, MAX_NOTE_LENGTH));
        } else {
            rebased = change.getStatus() == ChangeStatus.STALE;
            change.setLocalPath(truncate(localPath, MAX_LOCAL_PATH_LENGTH));
            change.setNote(truncate(note, MAX_NOTE_LENGTH));
            change.setReportedBy(reporterId);
            change.setOldScript(current);
            change.setBaseHash(currentHash);
            change.setProposedScript(proposedScript);
            change.setReportedAt(System.currentTimeMillis());
            change.setStatus(ChangeStatus.PENDING);
        }
        store.putNoSave(change);
        if (actor.isDevice() && !SyncAuthService.isDeviceActiveLocked(actor.getDeviceId())) {
            if (created) {
                store.removeNoSave(change.getId());
            }
            return result.element("status", "UNAUTHORIZED")
                    .element("message", "device is no longer active");
        }
        try {
            store.save();
        } catch (IOException e) {
            if (created) {
                store.removeNoSave(change.getId());
            }
            return result.element("status", "ERROR")
                    .element("message", "failed to persist state: " + e.getMessage());
        }
        JSONArray diff = toJsonLines(DiffService.unifiedDiff(current, proposedScript, 3));
        String changeId = change.getId();
        LOGGER.info(() -> "Script Sync: " + actor.getAuditLabel() + " reported change " + changeId
                + " for job " + job.getFullName() + " base=" + currentHash + " proposed=" + proposedHash);
        return result.element("status", "REPORTED").element("id", changeId)
                .element("jobFullName", job.getFullName()).element("created", created)
                .element("rebased", rebased)
                .element("baseHash", currentHash).element("proposedHash", proposedHash)
                .element("unifiedDiff", diff);
    }
```

Do not change `push`, `pushScript`, `dismiss`, or any other method in this task.

- [ ] **Step 4: Run the test and the existing integration tests**

Run: `mvn -B -Dtest=DeviceEnrollmentTest test`
Expected: `Tests run: 18, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.

Run: `mvn -B -Dtest=SyncServiceIntegrationTest test`
Expected: `Tests run: 11, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS` (existing tests unchanged).

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncService.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java
git commit -m "feat: add actor-aware SyncService.reportAs with revocation re-check"
```

---

### Task 10: API actor resolution and device access to `jobs`, `status`, `pull`, `report`

**Files:**
- Create: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceAuthApiTest.java`
- Create: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncCrumbExclusion.java`
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java`
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java`

- [ ] **Step 1: Write the failing tests**

Create `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceAuthApiTest.java`:

```java
package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import java.net.URL;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

/**
 * HTTP tests for device authentication, device scope, enrollment, revocation
 * and legacy admin authentication.
 */
public class DeviceAuthApiTest {

    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String INITIAL = "pipeline {\n  agent any\n  stages {\n    stage('a') {\n"
            + "      steps {\n        echo 'v1'\n      }\n    }\n  }\n}\n";
    private static final String UPDATED = INITIAL.replace("v1", "v2");

    @Before
    public void setUpSecurity() {
        SyncAuthService.resetForTests();
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        // Core's FullControlOnceLoggedInAuthorizationStrategy grants every permission to
        // logged-in users (admin) and, with anonymous read disabled, none to anonymous
        // callers. Device requests therefore exercise the device path and unauthenticated
        // requests get Jenkins' own 403. matrix-auth (which provides
        // GlobalMatrixAuthorizationStrategy) is not a dependency of this plugin.
        FullControlOnceLoggedInAuthorizationStrategy strategy = new FullControlOnceLoggedInAuthorizationStrategy();
        strategy.setAllowAnonymousRead(false);
        r.jenkins.setAuthorizationStrategy(strategy);
    }

    private JenkinsRule.WebClient anonymousClient() {
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.setPrintExceptions(false);
        return wc;
    }

    private static WebRequest request(JenkinsRule r, String path, HttpMethod method) throws Exception {
        return new WebRequest(new URL(r.getURL(), path), method);
    }

    private static WebResponse get(JenkinsRule.WebClient wc, JenkinsRule r, String path, String token)
            throws Exception {
        WebRequest req = request(r, path, HttpMethod.GET);
        if (token != null) {
            req.setAdditionalHeader("X-Script-Sync-Token", token);
        }
        return wc.getPage(req).getWebResponse();
    }

    private static WebResponse postJson(JenkinsRule.WebClient wc, JenkinsRule r, String path, String json,
                                        String token) throws Exception {
        WebRequest req = request(r, path, HttpMethod.POST);
        req.setAdditionalHeader("Content-Type", "application/json");
        if (token != null) {
            req.setAdditionalHeader("X-Script-Sync-Token", token);
        }
        req.setRequestBody(json);
        return wc.getPage(req).getWebResponse();
    }

    private static WebResponse postJsonAdmin(JenkinsRule.WebClient wc, JenkinsRule r, String path, String json)
            throws Exception {
        WebRequest req = request(r, path, HttpMethod.POST);
        req.setAdditionalHeader("Content-Type", "application/json");
        req.setRequestBody(json);
        wc.addCrumb(req);
        return wc.getPage(req).getWebResponse();
    }

    private String enrollDevice(String name) {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JSONObject enrolled = SyncAuthService.enroll(code, name, "127.0.0.1");
        assertEquals("ENROLLED", enrolled.getString("status"));
        return enrolled.getString("token");
    }

    private WorkflowJob createJob(String name) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(INITIAL, true));
        job.save();
        return job;
    }

    private static JSONObject json(WebResponse response) throws Exception {
        return JSONObject.fromObject(response.getContentAsString());
    }

    @Test
    public void deviceCanCallJobsStatusPullAndReport() throws Exception {
        createJob("demo");
        String token = enrollDevice("WORKSTATION-01");
        JenkinsRule.WebClient wc = anonymousClient();

        WebResponse jobs = get(wc, r, "script-sync-api/jobs", token);
        assertEquals(200, jobs.getStatusCode());
        assertEquals("demo", json(jobs).getJSONArray("jobs").getJSONObject(0).getString("name"));

        WebResponse status = get(wc, r, "script-sync-api/status?job=demo", token);
        assertEquals(200, status.getStatusCode());
        assertEquals(SyncService.scriptHash(INITIAL), json(status).getString("scriptHash"));

        WebResponse pull = get(wc, r, "script-sync-api/pull?job=demo", token);
        assertEquals(200, pull.getStatusCode());
        assertEquals(INITIAL, json(pull).getString("script"));

        String reportBody = new JSONObject().element("jobFullName", "demo").element("script", UPDATED)
                .element("localPath", "demo.groovy").element("note", "from device")
                .element("reportedBy", "spoofed").toString();
        WebResponse report = postJson(wc, r, "script-sync-api/report", reportBody, token);
        assertEquals(200, report.getStatusCode());
        JSONObject reported = json(report);
        assertEquals("REPORTED", reported.getString("status"));

        PendingChange change = PluginImpl.get().get(reported.getString("id"));
        assertNotNull(change);
        assertEquals("device:WORKSTATION-01", change.getReportedBy());
    }

    @Test
    public void missingCredentialsStillForbidden() throws Exception {
        createJob("demo");
        WebResponse response = get(anonymousClient(), r, "script-sync-api/jobs", null);
        assertEquals(403, response.getStatusCode());
    }

    @Test
    public void invalidDeviceTokenGets401() throws Exception {
        createJob("demo");
        WebResponse response = get(anonymousClient(), r, "script-sync-api/jobs", "pss_not-a-real-token");
        assertEquals(401, response.getStatusCode());
        assertEquals("UNAUTHORIZED", json(response).getString("status"));
        assertTrue(json(response).has("message"));
    }
}
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `mvn -B -Dtest=DeviceAuthApiTest test`
Expected: FAIL. `deviceCanCallJobsStatusPullAndReport` and `invalidDeviceTokenGets401` fail with status `403` instead of `200`/`401` (the endpoints only check `ADMINISTER`); `missingCredentialsStillForbidden` passes. At least one `AssertionError` or `expected:<200> but was:<403>`.

- [ ] **Step 3: Add `resolve` to `SyncAuthService.java`**

Add imports at the top of `SyncAuthService.java`:

```java
import jenkins.model.Jenkins;
import org.kohsuke.stapler.StaplerRequest;
```

Insert immediately before the final closing brace of `SyncAuthService`:

```java
    /** Thrown when a presented device token is invalid, unknown or revoked. */
    public static final class InvalidTokenException extends Exception {
        private static final long serialVersionUID = 1L;

        InvalidTokenException() {
            super("invalid device token");
        }
    }

    /**
     * Resolves the caller: admin first (session or Basic user plus API token
     * with ADMINISTER), then device via the {@code X-Script-Sync-Token} header.
     *
     * @return the actor, or null when the request carries no usable credentials
     *         so the API can let Jenkins deny it with its own 403 response
     * @throws InvalidTokenException when a token header is present but invalid,
     *         unknown, oversized or revoked
     */
    public static SyncActor resolve(StaplerRequest req) throws InvalidTokenException {
        Jenkins jenkins = Jenkins.get();
        if (jenkins.hasPermission(Jenkins.ADMINISTER)) {
            return SyncActor.admin(SyncService.currentUserId());
        }
        String header = req == null ? null : req.getHeader(TOKEN_HEADER);
        if (header == null || header.trim().isEmpty()) {
            return null;
        }
        SyncActor actor = authenticate(header);
        if (actor == null) {
            throw new InvalidTokenException();
        }
        return actor;
    }
```

- [ ] **Step 4: Create `ScriptSyncCrumbExclusion.java`**

Create `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncCrumbExclusion.java`:

```java
package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.security.csrf.CrumbExclusion;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;

/**
 * Exempts {@code /script-sync-api/} from CSRF crumb checks. Endpoints
 * authenticate via Jenkins admin authorization, Basic API tokens or the
 * {@code X-Script-Sync-Token} device header, and unauthenticated enrollment
 * must work from a headless setup script without a browser session.
 */
@Extension
public class ScriptSyncCrumbExclusion extends CrumbExclusion {

    static final String API_PREFIX = "/script-sync-api/";

    @Override
    public boolean process(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws IOException, ServletException {
        String path = req.getRequestURI();
        String contextPath = req.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && path.startsWith(contextPath)) {
            path = path.substring(contextPath.length());
        }
        if (path.startsWith(API_PREFIX)) {
            chain.doFilter(req, resp);
            return true;
        }
        return false;
    }
}
```

- [ ] **Step 5: Rewrite `ScriptSyncApi.java` for actor resolution**

Replace the entire file `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java` with:

```java
package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.model.UnprotectedRootAction;
import java.io.IOException;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.kohsuke.stapler.StaplerRequest;
import org.kohsuke.stapler.StaplerResponse;
import org.kohsuke.stapler.verb.POST;

/**
 * REST API for the local watcher, mounted at /script-sync-api.
 *
 * <p>Implements {@link UnprotectedRootAction} so Jenkins does not require the
 * global READ permission before dispatcher entry: device tokens and
 * unauthenticated enrollment must reach these endpoints even when anonymous
 * callers have no READ permission. Every endpoint authenticates itself
 * (admin first, then device via {@code X-Script-Sync-Token}); admin-only
 * actions still call {@code checkPermission(ADMINISTER)}.</p>
 *
 * <p>Authentication is resolved admin first (Jenkins session or Basic user
 * plus API token with ADMINISTER), then device via the
 * {@code X-Script-Sync-Token} header. Requests with no usable credentials are
 * denied by Jenkins with its own 403 response. Device tokens are limited to
 * {@code jobs}, {@code status}, {@code pull} and {@code report}.</p>
 */
@Extension
public class ScriptSyncApi implements UnprotectedRootAction {

    @Override
    public String getUrlName() {
        return "script-sync-api";
    }

    @Override
    public String getIconFileName() {
        return null;
    }

    @Override
    public String getDisplayName() {
        return null;
    }

    /** GET /script-sync-api/jobs — all pipeline jobs with their script hashes. */
    public void doJobs(StaplerRequest req, StaplerResponse rsp) throws IOException {
        if (resolveActor(req, rsp) == null) {
            return;
        }
        JSONArray arr = new JSONArray();
        for (WorkflowJob job : Jenkins.get().getAllItems(WorkflowJob.class)) {
            arr.add(SyncService.describeJob(job));
        }
        respondJson(rsp, 200, new JSONObject().element("jobs", arr));
    }

    /** GET /script-sync-api/pull?job=... — the current inline script of one job. */
    public void doPull(StaplerRequest req, StaplerResponse rsp) throws IOException {
        if (resolveActor(req, rsp) == null) {
            return;
        }
        String name = req.getParameter("job");
        WorkflowJob job = SyncService.findJob(name);
        if (job == null) {
            respondError(rsp, 404, "JOB_NOT_FOUND", "no pipeline job named " + name);
            return;
        }
        String script = SyncService.currentScript(job);
        if (script == null) {
            respondError(rsp, 409, "UNSUPPORTED", "definitionType=" + SyncService.definitionType(job));
            return;
        }
        JSONObject body = new JSONObject()
                .element("jobFullName", job.getFullName())
                .element("definitionType", SyncService.definitionType(job))
                .element("sandbox", SyncService.isSandbox(job))
                .element("scriptHash", SyncService.scriptHash(script))
                .element("script", script);
        respondJson(rsp, 200, body);
    }

    /** GET /script-sync-api/status?job=... — light-weight state for the watcher. */
    public void doStatus(StaplerRequest req, StaplerResponse rsp) throws IOException {
        if (resolveActor(req, rsp) == null) {
            return;
        }
        String name = req.getParameter("job");
        WorkflowJob job = SyncService.findJob(name);
        if (job == null) {
            respondError(rsp, 404, "JOB_NOT_FOUND", "no pipeline job named " + name);
            return;
        }
        respondJson(rsp, 200, SyncService.describeJob(job));
    }

    /** POST /script-sync-api/report — record a local change. */
    @POST
    public void doReport(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        // reportedBy is derived from the authenticated actor; client fields are ignored.
        JSONObject result = SyncService.reportAs(actor,
                p(body, "jobFullName"),
                p(body, "script"),
                p(body, "localPath"),
                p(body, "note"));
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** POST /script-sync-api/push — apply pending change by id, or push script directly. */
    @POST
    public void doPush(StaplerRequest req, StaplerResponse rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        String id = p(body, "id");
        JSONObject result;
        if (id != null && !id.isEmpty()) {
            result = SyncService.push(id);
        } else {
            result = SyncService.pushScript(p(body, "jobFullName"), p(body, "script"));
        }
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** POST /script-sync-api/dismiss — drop a pending change. */
    @POST
    public void doDismiss(StaplerRequest req, StaplerResponse rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        JSONObject result = SyncService.dismiss(p(body, "id"));
        respondJson(rsp, statusCodeFor(result), result);
    }

    /**
     * Resolves an admin (session or Basic API token) or a device token. Writes a
     * 401 JSON response for an invalid device token; with no usable credentials
     * it calls {@code checkPermission} so Jenkins produces its own 403 response.
     */
    private static SyncActor resolveActor(StaplerRequest req, StaplerResponse rsp) throws IOException {
        try {
            SyncActor actor = SyncAuthService.resolve(req);
            if (actor == null) {
                Jenkins.get().checkPermission(Jenkins.ADMINISTER);
                return SyncActor.admin(SyncService.currentUserId());
            }
            return actor;
        } catch (SyncAuthService.InvalidTokenException e) {
            respondError(rsp, 401, "UNAUTHORIZED", "invalid or revoked device token");
            return null;
        }
    }

    private static int statusCodeFor(JSONObject result) {
        switch (result.optString("status")) {
            case "JOB_NOT_FOUND":
            case "NOT_FOUND":
                return 404;
            case "UNSUPPORTED":
            case "NOT_ACTIONABLE":
            case "LIMIT_REACHED":
                return 409;
            case "TOO_LARGE":
                return 413;
            case "UNAUTHORIZED":
                return 401;
            case "ERROR":
                return 400;
            default:
                return 200;
        }
    }

    private static String p(JSONObject body, String key) {
        if (body != null && body.containsKey(key)) {
            Object value = body.get(key);
            return value == null ? null : String.valueOf(value);
        }
        return null;
    }

    private static String stringField(JSONObject body, String key) {
        if (body == null || !body.has(key)) {
            return null;
        }
        Object value = body.get(key);
        return value instanceof String ? (String) value : null;
    }

    private static boolean isJsonContentType(String contentType) {
        String type = contentType.split(";", 2)[0].trim().toLowerCase(java.util.Locale.ROOT);
        return "application/json".equals(type) || type.endsWith("+json");
    }

    private static JSONObject readJson(StaplerRequest req) throws IOException, ApiException {
        String contentType = req.getContentType();
        if (contentType != null && !contentType.trim().isEmpty() && !isJsonContentType(contentType)) {
            throw new ApiException(415, "UNSUPPORTED_MEDIA_TYPE", "Content-Type must be application/json");
        }
        if (req.getContentLengthLong() > SyncService.MAX_REQUEST_BODY_BYTES) {
            throw new ApiException(413, "TOO_LARGE",
                    "request body exceeds " + SyncService.MAX_REQUEST_BODY_BYTES + " bytes");
        }
        StringBuilder sb = new StringBuilder();
        char[] buffer = new char[4096];
        int read;
        try (java.io.BufferedReader reader = req.getReader()) {
            while ((read = reader.read(buffer)) != -1) {
                sb.append(buffer, 0, read);
                if (sb.length() > SyncService.MAX_REQUEST_BODY_BYTES) {
                    throw new ApiException(413, "TOO_LARGE",
                            "request body exceeds " + SyncService.MAX_REQUEST_BODY_BYTES + " bytes");
                }
            }
        }
        String text = sb.toString().trim();
        if (text.isEmpty()) {
            return new JSONObject();
        }
        try {
            return JSONObject.fromObject(text);
        } catch (RuntimeException e) {
            throw new ApiException(400, "BAD_REQUEST", "invalid JSON body: " + e.getMessage());
        }
    }

    private static void respondJson(StaplerResponse rsp, int status, JSONObject body) throws IOException {
        rsp.setStatus(status);
        rsp.setContentType("application/json;charset=UTF-8");
        rsp.getWriter().print(body.toString());
        rsp.getWriter().flush();
    }

    private static void respondError(StaplerResponse rsp, int status, String code, String message) throws IOException {
        respondJson(rsp, status, new JSONObject().element("status", code).element("message", message));
    }

    private static final class ApiException extends Exception {
        private final int status;
        private final String code;

        ApiException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }
}
```

- [ ] **Step 6: Run the tests to verify they pass**

Run: `mvn -B -Dtest=DeviceAuthApiTest test`
Expected: `Tests run: 3, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.

- [ ] **Step 7: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncCrumbExclusion.java pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceAuthApiTest.java
git commit -m "feat: resolve admins first and allow device tokens on read and report endpoints"
```

---

### Task 11: Admin-only `push`, `dismiss`, and `POST /revoke`

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceAuthApiTest.java`

- [ ] **Step 1: Write the failing tests**

Add to `DeviceAuthApiTest.java`:

```java
    @Test
    public void deviceCannotPushDismissOrRevoke() throws Exception {
        WorkflowJob job = createJob("demo");
        String token = enrollDevice("WORKSTATION-01");
        String changeId = SyncService.report("demo", UPDATED, "demo.groovy", null, "admin").getString("id");
        String deviceId = PluginImpl.get().listDevices().get(0).getId();
        JenkinsRule.WebClient wc = anonymousClient();

        WebResponse push = postJson(wc, r, "script-sync-api/push",
                new JSONObject().element("id", changeId).toString(), token);
        assertEquals(403, push.getStatusCode());
        assertEquals("FORBIDDEN", json(push).getString("status"));
        assertTrue(json(push).getString("message").toLowerCase().contains("device"));

        WebResponse dismiss = postJson(wc, r, "script-sync-api/dismiss",
                new JSONObject().element("id", changeId).toString(), token);
        assertEquals(403, dismiss.getStatusCode());
        assertEquals("FORBIDDEN", json(dismiss).getString("status"));

        WebResponse revoke = postJson(wc, r, "script-sync-api/revoke",
                new JSONObject().element("deviceId", deviceId).toString(), token);
        assertEquals(403, revoke.getStatusCode());
        assertEquals("FORBIDDEN", json(revoke).getString("status"));

        assertEquals(ChangeStatus.PENDING, PluginImpl.get().get(changeId).getStatus());
        assertFalse(PluginImpl.get().findDevice(deviceId).isRevoked());
        assertEquals(INITIAL, SyncService.currentScript(job));
    }

    @Test
    public void adminCanRevokeDeviceThroughApi() throws Exception {
        String token = enrollDevice("WORKSTATION-01");
        String deviceId = PluginImpl.get().listDevices().get(0).getId();
        JenkinsRule.WebClient admin = r.createWebClient();
        admin.login("admin");

        WebResponse revoke = postJsonAdmin(admin, r, "script-sync-api/revoke",
                new JSONObject().element("deviceId", deviceId).toString());
        assertEquals(200, revoke.getStatusCode());
        JSONObject body = json(revoke);
        assertEquals("REVOKED", body.getString("status"));
        assertEquals(deviceId, body.getString("deviceId"));
        assertFalse(body.getBoolean("alreadyRevoked"));
        assertEquals(401, get(anonymousClient(), r, "script-sync-api/jobs", token).getStatusCode());

        WebResponse again = postJsonAdmin(admin, r, "script-sync-api/revoke",
                new JSONObject().element("deviceId", deviceId).toString());
        assertEquals(200, again.getStatusCode());
        assertTrue(json(again).getBoolean("alreadyRevoked"));

        WebResponse unknown = postJsonAdmin(admin, r, "script-sync-api/revoke",
                new JSONObject().element("deviceId", "missing-device").toString());
        assertEquals(404, unknown.getStatusCode());
        assertEquals("DEVICE_NOT_FOUND", json(unknown).getString("status"));

        WebResponse blank = postJsonAdmin(admin, r, "script-sync-api/revoke", "{}");
        assertEquals(400, blank.getStatusCode());
        assertEquals("BAD_REQUEST", json(blank).getString("status"));
    }
```

Also add `import static org.junit.Assert.assertFalse;` to the static imports of `DeviceAuthApiTest.java`.

- [ ] **Step 2: Run the tests to verify they fail**

Run: `mvn -B -Dtest=DeviceAuthApiTest test`
Expected: FAIL. Device push/dismiss/revoke receive non-JSON 403 (or 404 for `/revoke`) so `json(...)` fails or status assertions fail; `adminCanRevokeDeviceThroughApi` gets 404 for `/revoke`.

- [ ] **Step 3: Update `ScriptSyncApi.java`**

(a) Replace the body of `doPush` up to the JSON parse with:

```java
    @POST
    public void doPush(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        JSONObject body;
```

(The existing `doPush` begins `Jenkins.get().checkPermission(Jenkins.ADMINISTER); JSONObject body;` — replace those two lines and the method's `@POST`/signature line as shown.)

(b) Replace the corresponding two opening lines of `doDismiss`:

```java
    @POST
    public void doDismiss(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        JSONObject body;
```

(c) Add `doRevoke` immediately after `doDismiss` (before `resolveActor`):

```java
    /** POST /script-sync-api/revoke — admin-only device revocation. */
    @POST
    public void doRevoke(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        JSONObject result = SyncAuthService.revoke(stringField(body, "deviceId"), SyncService.currentUserId());
        int status = statusCodeFor(result);
        if ("ERROR".equals(result.optString("status"))) {
            status = 500;
        }
        respondJson(rsp, status, result);
    }
```

(d) Add `requireAdmin` immediately before `resolveActor`:

```java
    /** Device actors get 403 FORBIDDEN with an explanatory message. */
    private static boolean requireAdmin(SyncActor actor, StaplerResponse rsp) throws IOException {
        if (actor.isDevice()) {
            respondError(rsp, 403, "FORBIDDEN", "device tokens cannot perform this action; use an admin session or API token");
            return false;
        }
        return true;
    }
```

(e) Replace `statusCodeFor` with:

```java
    private static int statusCodeFor(JSONObject result) {
        switch (result.optString("status")) {
            case "JOB_NOT_FOUND":
            case "NOT_FOUND":
            case "DEVICE_NOT_FOUND":
                return 404;
            case "UNSUPPORTED":
            case "NOT_ACTIONABLE":
            case "LIMIT_REACHED":
            case "DEVICE_LIMIT_REACHED":
                return 409;
            case "TOO_LARGE":
                return 413;
            case "UNAUTHORIZED":
            case "INVALID_CODE":
                return 401;
            case "FORBIDDEN":
                return 403;
            case "TOO_MANY_ATTEMPTS":
                return 429;
            case "BAD_REQUEST":
            case "ERROR":
                return 400;
            default:
                return 200;
        }
    }
```

- [ ] **Step 4: Run the tests to verify they pass**

Run: `mvn -B -Dtest=DeviceAuthApiTest test`
Expected: `Tests run: 5, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceAuthApiTest.java
git commit -m "feat: restrict push, dismiss and revoke to admins and add POST /revoke"
```

---

### Task 12: Unauthenticated `POST /script-sync-api/enroll`

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceAuthApiTest.java`

- [ ] **Step 1: Write the failing test**

Add to `DeviceAuthApiTest.java`:

```java
    @Test
    public void enrollEndpointIsUnauthenticatedOneTimeAndNoStore() throws Exception {
        createJob("demo");
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JenkinsRule.WebClient wc = anonymousClient();

        WebResponse enrolled = postJson(wc, r, "script-sync-api/enroll",
                new JSONObject().element("code", code).element("deviceName", "WORKSTATION-01").toString(),
                null);
        assertEquals(200, enrolled.getStatusCode());
        JSONObject body = json(enrolled);
        assertEquals("ENROLLED", body.getString("status"));
        String token = body.getString("token");
        assertTrue(token.startsWith("pss_"));
        assertEquals(47, token.length());
        assertNotNull(body.getString("deviceId"));
        assertEquals("WORKSTATION-01", body.getString("deviceName"));
        assertTrue(body.getLong("createdAt") > 0);
        String cacheControl = enrolled.getResponseHeaderValue("Cache-Control");
        assertNotNull(cacheControl);
        assertTrue(cacheControl.contains("no-store"));

        // The token returned here immediately authorizes a device request.
        assertEquals(200, get(wc, r, "script-sync-api/jobs", token).getStatusCode());

        WebResponse reused = postJson(wc, r, "script-sync-api/enroll",
                new JSONObject().element("code", code).element("deviceName", "WORKSTATION-02").toString(),
                null);
        assertEquals(401, reused.getStatusCode());
        assertEquals("INVALID_CODE", json(reused).getString("status"));
        assertTrue(reused.getResponseHeaderValue("Cache-Control").contains("no-store"));

        WebResponse badName = postJson(wc, r, "script-sync-api/enroll",
                new JSONObject().element("code", code).element("deviceName", "   ").toString(), null);
        assertEquals(400, badName.getStatusCode());
        assertEquals("BAD_REQUEST", json(badName).getString("status"));

        WebResponse shortCode = postJson(wc, r, "script-sync-api/enroll",
                new JSONObject().element("code", "short").element("deviceName", "DEV").toString(), null);
        assertEquals(400, shortCode.getStatusCode());
        assertEquals("BAD_REQUEST", json(shortCode).getString("status"));

        WebResponse missing = postJson(wc, r, "script-sync-api/enroll", "{}", null);
        assertEquals(400, missing.getStatusCode());
        assertEquals("BAD_REQUEST", json(missing).getString("status"));
    }
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `mvn -B -Dtest=DeviceAuthApiTest test`
Expected: FAIL. `enrollEndpointIsUnauthenticatedOneTimeAndNoStore` receives `404` (no `doEnroll` route) or `403` instead of `200`; other tests pass.

- [ ] **Step 3: Add `doEnroll` to `ScriptSyncApi.java`**

Insert the following method immediately after `doDismiss` and before `doRevoke`:

```java
    /**
     * POST /script-sync-api/enroll — exchanges a one-time enrollment code for
     * a per-device token. Unauthenticated by design (the code is the
     * credential) and crumb-exempt via {@link ScriptSyncCrumbExclusion}.
     */
    @POST
    public void doEnroll(StaplerRequest req, StaplerResponse rsp) throws IOException {
        rsp.setHeader("Cache-Control", "no-store");
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        JSONObject result = SyncAuthService.enroll(
                stringField(body, "code"), stringField(body, "deviceName"), req.getRemoteAddr());
        if ("TOO_MANY_ATTEMPTS".equals(result.optString("status"))) {
            rsp.setHeader("Retry-After", String.valueOf(result.optLong("retryAfterSeconds", 60L)));
        }
        int status = "ERROR".equals(result.optString("status")) ? 500 : statusCodeFor(result);
        respondJson(rsp, status, result);
    }
```

- [ ] **Step 4: Run the test to verify it passes**

Run: `mvn -B -Dtest=DeviceAuthApiTest test`
Expected: `Tests run: 6, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceAuthApiTest.java
git commit -m "feat: expose unauthenticated one-time POST /enroll with no-store responses"
```

---

### Task 13: Enrollment failure throttle (10 failures / 60s, 429 + `Retry-After`)

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceAuthApiTest.java`

- [ ] **Step 1: Write the failing tests**

Add to `DeviceEnrollmentTest.java`:

```java
    @Test
    public void enrollmentThrottleBlocksAfterTenFailures() {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        String wrong = "AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG-HHHH";
        for (int i = 0; i < SyncAuthService.MAX_ENROLLMENT_FAILURES; i++) {
            assertEquals("INVALID_CODE", SyncAuthService.enroll(wrong, "DEV", "127.0.0.1").getString("status"));
        }
        JSONObject throttled = SyncAuthService.enroll(code, "DEV", "127.0.0.1");
        assertEquals("TOO_MANY_ATTEMPTS", throttled.getString("status"));
        long retryAfter = throttled.getLong("retryAfterSeconds");
        assertTrue(retryAfter >= 1L);
        assertTrue(retryAfter <= 60L);
        assertEquals(0, PluginImpl.get().deviceCount());
        assertEquals(0L, PluginImpl.get().getEnrollmentCode().getConsumedAt());

        // Malformed values are rejected before throttling and never consume the code.
        assertEquals("BAD_REQUEST", SyncAuthService.enroll("short", "DEV", "127.0.0.1").getString("status"));

        // Clearing the in-memory failure window restores enrollment.
        SyncAuthService.resetForTests();
        assertEquals("ENROLLED", SyncAuthService.enroll(code, "DEV", "127.0.0.1").getString("status"));
    }
```

Add to `DeviceAuthApiTest.java`:

```java
    @Test
    public void enrollThrottleReturns429WithRetryAfter() throws Exception {
        JenkinsRule.WebClient wc = anonymousClient();
        String wrong = "AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG-HHHH";
        for (int i = 0; i < SyncAuthService.MAX_ENROLLMENT_FAILURES; i++) {
            WebResponse attempt = postJson(wc, r, "script-sync-api/enroll",
                    new JSONObject().element("code", wrong).element("deviceName", "DEV").toString(), null);
            assertEquals(401, attempt.getStatusCode());
        }
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        WebResponse throttled = postJson(wc, r, "script-sync-api/enroll",
                new JSONObject().element("code", code).element("deviceName", "DEV").toString(), null);
        assertEquals(429, throttled.getStatusCode());
        assertEquals("TOO_MANY_ATTEMPTS", json(throttled).getString("status"));
        String retryAfter = throttled.getResponseHeaderValue("Retry-After");
        assertNotNull(retryAfter);
        long seconds = Long.parseLong(retryAfter);
        assertTrue(seconds >= 1L && seconds <= 60L);
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `mvn -B -Dtest=DeviceEnrollmentTest,DeviceAuthApiTest test`
Expected: FAIL. `enrollmentThrottleBlocksAfterTenFailures` gets `ENROLLED` instead of `TOO_MANY_ATTEMPTS`; `enrollThrottleReturns429WithRetryAfter` gets `200` instead of `429` and `Retry-After` is null.

- [ ] **Step 3: Add throttling to `SyncAuthService.java`**

(a) Replace `resetForTests`:

```java
    /** Resets in-memory static state; package-private for tests. */
    static void resetForTests() {
        synchronized (DEVICE_LOCK) {
            LAST_USED_PERSISTED.clear();
        }
    }
```

with:

```java
    /** Resets in-memory static state (failure window and lastUsed cache); package-private for tests. */
    static void resetForTests() {
        synchronized (DEVICE_LOCK) {
            LAST_USED_PERSISTED.clear();
            FAILURES.clear();
        }
    }

    /** Drops failure timestamps older than the throttle window; caller holds DEVICE_LOCK. */
    private static void pruneFailures(long now) {
        while (!FAILURES.isEmpty() && now - FAILURES.peekFirst() >= FAILED_ENROLLMENT_WINDOW_MS) {
            FAILURES.removeFirst();
        }
    }
```

(b) In `enroll`, replace:

```java
        synchronized (DEVICE_LOCK) {
            EnrollmentCode stored = store.getEnrollmentCode();
            long now = System.currentTimeMillis();
            boolean matches = stored != null
                    && stored.getConsumedAt() == 0
                    && stored.getExpiresAt() > now
                    && constantTimeEqualsHex(codeHash, stored.getCodeHash());
            if (!matches) {
                return new JSONObject().element("status", "INVALID_CODE")
                        .element("message", "enrollment code is invalid, expired, or already used");
            }
```

with:

```java
        synchronized (DEVICE_LOCK) {
            long now = System.currentTimeMillis();
            pruneFailures(now);
            if (FAILURES.size() >= MAX_ENROLLMENT_FAILURES) {
                long remainingMs = FAILURES.peekFirst() + FAILED_ENROLLMENT_WINDOW_MS - now;
                long retryAfterSeconds = Math.max(1L, Math.min(60L, (remainingMs + 999L) / 1000L));
                return new JSONObject().element("status", "TOO_MANY_ATTEMPTS")
                        .element("message", "too many failed enrollment attempts; try again later")
                        .element("retryAfterSeconds", retryAfterSeconds);
            }
            EnrollmentCode stored = store.getEnrollmentCode();
            boolean matches = stored != null
                    && stored.getConsumedAt() == 0
                    && stored.getExpiresAt() > now
                    && constantTimeEqualsHex(codeHash, stored.getCodeHash());
            if (!matches) {
                FAILURES.addLast(now);
                pruneFailures(now);
                return new JSONObject().element("status", "INVALID_CODE")
                        .element("message", "enrollment code is invalid, expired, or already used");
            }
```

- [ ] **Step 4: Run the tests to verify they pass**

Run: `mvn -B -Dtest=DeviceEnrollmentTest,DeviceAuthApiTest test`
Expected: `Tests run: 26, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS` (19 enrollment service tests plus 7 API tests).

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncAuthService.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceEnrollmentTest.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceAuthApiTest.java
git commit -m "feat: throttle failed enrollment attempts to 10 per minute"
```

---

### Task 14: Legacy admin auth, admin precedence, malformed JSON, oversized body, and CSRF-enabled enrollment tests

**Files:**
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceAuthApiTest.java`

- [ ] **Step 1: Write the failing/completion tests**

Add to `DeviceAuthApiTest.java` the import `import hudson.security.csrf.DefaultCrumbIssuer;` and these tests:

```java
    @Test
    public void legacyAdminBasicPasswordAndApiTokenStillWork() throws Exception {
        WorkflowJob job = createJob("demo");
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        String deviceToken = SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1").getString("token");

        JenkinsRule.WebClient basic = r.createWebClient();
        basic.setThrowExceptionOnFailingStatusCode(false);
        basic.withBasicCredentials("admin", "admin");
        assertEquals(200, get(basic, r, "script-sync-api/jobs", null).getStatusCode());
        WebResponse reported = postJson(basic, r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "demo").element("script", UPDATED)
                        .element("localPath", "demo.groovy").element("note", "legacy")
                        .element("reportedBy", "spoofed").toString(), null);
        assertEquals(200, reported.getStatusCode());
        String changeId = json(reported).getString("id");
        // reportedBy comes from the authenticated admin, never the request body.
        assertEquals("admin", PluginImpl.get().get(changeId).getReportedBy());

        JenkinsRule.WebClient apiToken = r.createWebClient();
        apiToken.setThrowExceptionOnFailingStatusCode(false);
        apiToken.withBasicApiToken("admin");
        WebResponse pushed = postJson(apiToken, r, "script-sync-api/push",
                new JSONObject().element("id", changeId).toString(), null);
        assertEquals(200, pushed.getStatusCode());
        assertEquals("APPLIED", json(pushed).getString("status"));
        assertEquals(UPDATED, SyncService.currentScript(job));

        WebResponse secondReport = postJson(apiToken, r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "demo").element("script", INITIAL).toString(), null);
        assertEquals(200, secondReport.getStatusCode());
        WebResponse dismissed = postJson(apiToken, r, "script-sync-api/dismiss",
                new JSONObject().element("id", json(secondReport).getString("id")).toString(), null);
        assertEquals(200, dismissed.getStatusCode());
        assertEquals("DISMISSED", json(dismissed).getString("status"));

        // Device token path is still valid and distinct.
        assertEquals(200, get(anonymousClient(), r, "script-sync-api/jobs", deviceToken).getStatusCode());
    }

    @Test
    public void adminWinsWhenBothAdminAndDeviceHeadersPresent() throws Exception {
        createJob("demo");
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        String deviceToken = SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1").getString("token");
        SyncAuthService.revoke(PluginImpl.get().listDevices().get(0).getId(), "admin");

        JenkinsRule.WebClient admin = r.createWebClient();
        admin.setThrowExceptionOnFailingStatusCode(false);
        admin.withBasicApiToken("admin");
        WebRequest req = request(r, "script-sync-api/jobs", HttpMethod.GET);
        req.setAdditionalHeader("X-Script-Sync-Token", deviceToken);
        WebResponse response = admin.getPage(req).getWebResponse();
        assertEquals(200, response.getStatusCode());
        assertEquals("demo", json(response).getJSONArray("jobs").getJSONObject(0).getString("name"));
    }

    @Test
    public void enrollWorksWithoutLoginWhenCsrfIsEnabled() throws Exception {
        r.jenkins.setCrumbIssuer(new DefaultCrumbIssuer(false));
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        WebResponse response = postJson(anonymousClient(), r, "script-sync-api/enroll",
                new JSONObject().element("code", code).element("deviceName", "CSRF-DEVICE").toString(), null);
        assertEquals(200, response.getStatusCode());
        assertEquals("ENROLLED", json(response).getString("status"));
    }

    @Test
    public void enrollRejectsMalformedJsonWrongContentTypeAndOversizedBody() throws Exception {
        JenkinsRule.WebClient wc = anonymousClient();
        WebRequest malformed = request(r, "script-sync-api/enroll", HttpMethod.POST);
        malformed.setAdditionalHeader("Content-Type", "application/json");
        malformed.setRequestBody("{not json");
        WebResponse malformedResponse = wc.getPage(malformed).getWebResponse();
        assertEquals(400, malformedResponse.getStatusCode());
        assertEquals("BAD_REQUEST", json(malformedResponse).getString("status"));

        WebRequest formPost = request(r, "script-sync-api/enroll", HttpMethod.POST);
        formPost.setAdditionalHeader("Content-Type", "application/x-www-form-urlencoded");
        formPost.setRequestBody("code=x&deviceName=y");
        WebResponse formResponse = wc.getPage(formPost).getWebResponse();
        assertEquals(415, formResponse.getStatusCode());
        assertEquals("UNSUPPORTED_MEDIA_TYPE", json(formResponse).getString("status"));

        StringBuilder huge = new StringBuilder();
        huge.append("{\"code\":\"");
        while (huge.length() < SyncService.MAX_REQUEST_BODY_BYTES + 100) {
            huge.append("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA");
        }
        huge.append("\"}");
        WebRequest oversized = request(r, "script-sync-api/enroll", HttpMethod.POST);
        oversized.setAdditionalHeader("Content-Type", "application/json");
        oversized.setRequestBody(huge.toString());
        WebResponse oversizedResponse = wc.getPage(oversized).getWebResponse();
        assertEquals(413, oversizedResponse.getStatusCode());
        assertEquals("TOO_LARGE", json(oversizedResponse).getString("status"));
    }
```

- [ ] **Step 2: Run the tests**

Run: `mvn -B -Dtest=DeviceAuthApiTest test`
Expected: `Tests run: 11, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`. The dummy security realm accepts user `admin` with password `admin`, so `withBasicCredentials("admin", "admin")` authenticates. `readJson` returns `415 UNSUPPORTED_MEDIA_TYPE` for `application/x-www-form-urlencoded` because the header is non-empty and not JSON.

- [ ] **Step 3: Commit**

```powershell
git add pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/DeviceAuthApiTest.java
git commit -m "test: cover legacy admin auth, precedence, malformed JSON and CSRF-enabled enrollment"
```

---

### Task 15: Dashboard device-enrollment section, device table, and CSS

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java`
- Modify: `pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/index.jelly`
- Modify: `pipeline-script-sync/src/main/webapp/css/script-sync.css`
- Create: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/SyncDashboardSetupUiTest.java`

- [ ] **Step 1: Write the failing UI test**

Create `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/SyncDashboardSetupUiTest.java`:

```java
package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import java.io.File;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.htmlunit.html.HtmlElement;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

/**
 * Browser tests for the device enrollment setup UI on the Script Sync dashboard.
 */
public class SyncDashboardSetupUiTest {

    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String INITIAL = "pipeline {\n  agent any\n  stages {\n    stage('a') {\n"
            + "      steps {\n        echo 'v1'\n      }\n    }\n  }\n}\n";
    private static final String UPDATED = INITIAL.replace("v1", "v2");

    @Before
    public void setUpSecurity() {
        SyncAuthService.resetForTests();
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        FullControlOnceLoggedInAuthorizationStrategy strategy = new FullControlOnceLoggedInAuthorizationStrategy();
        strategy.setAllowAnonymousRead(false);
        r.jenkins.setAuthorizationStrategy(strategy);
    }

    private JenkinsRule.WebClient adminClient() throws Exception {
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.login("admin");
        return wc;
    }

    private WorkflowJob createJob(String name) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(INITIAL, true));
        job.save();
        return job;
    }

    @Test
    public void dashboardShowsEnrollmentSectionAndDeviceTable() throws Exception {
        HtmlPage page = adminClient().goTo("manage/script-sync/");
        assertNotNull(page.getFirstByXPath("//h2[normalize-space(.)='Device enrollment']"));
        assertNotNull(page.getFormByName("generateCode"));
        assertNotNull(page.getFormByName("prune"));
        assertNotNull(page.getFirstByXPath("//pre[contains(@class, 'script-sync-command')]"));
        assertNotNull(page.getFirstByXPath("//*[contains(., 'No devices enrolled yet')]"));
        // Existing review table and filters are still rendered.
        assertNotNull(page.getFirstByXPath("//a[contains(@href, '?status=PENDING')]"));
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

Run: `mvn -B -Dtest=SyncDashboardSetupUiTest test`
Expected: FAIL. `AssertionError` on the missing `Device enrollment` heading (or `getFormByName("generateCode")` returns null).

- [ ] **Step 3: Add the dashboard getters to `SyncDashboard.java`**

Insert immediately after `getActionableCount()`:

```java
    /** Enrolled devices, active first and newest first; empty when the plugin is not ready. */
    public List<SyncDevice> getDevices() {
        PluginImpl store = PluginImpl.get();
        return store == null ? java.util.Collections.<SyncDevice>emptyList() : store.listDevices();
    }

    public int getDeviceLimit() {
        return SyncAuthService.MAX_DEVICES;
    }

    public int getEnrollmentTtlMinutes() {
        return 15;
    }

    /** Jenkins root URL for the current request, always ending with a slash. */
    public String getJenkinsRootUrl() {
        Jenkins jenkins = Jenkins.get();
        String root = jenkins.getRootUrlFromRequest();
        if (root == null || root.isEmpty()) {
            root = jenkins.getRootUrl();
        }
        if (root == null || root.isEmpty()) {
            root = "";
        }
        return root.endsWith("/") ? root : root + "/";
    }

    /** Copy-ready setup command using the root URL without its trailing slash. */
    public String getSetupCommand() {
        String root = getJenkinsRootUrl();
        if (root.endsWith("/")) {
            root = root.substring(0, root.length() - 1);
        }
        return "powershell -ExecutionPolicy Bypass -File .\\watcher\\setup.ps1 -JenkinsUrl \"" + root + "\"";
    }

    /** "Never" for an unused device, otherwise the dashboard timestamp format. */
    public String formatLastUsed(long epochMillis) {
        return epochMillis <= 0 ? "Never" : formatTimestamp(epochMillis);
    }
```

- [ ] **Step 4: Add the enrollment section to `SyncDashboard/index.jelly`**

Insert this block immediately after the result-alert `</j:if>` and before the `<p>` that renders `${it.actionableCount}`:

```xml
      <section class="script-sync-setup">
        <h2>Device enrollment</h2>
        <p>
          A device token grants read access to pipeline scripts and permission to
          report pending changes, but not push or dismiss. Generate a one-time
          code, then run <code>watcher\setup.ps1</code> and type the code when
          prompted. Codes expire after ${it.enrollmentTtlMinutes} minutes and can
          be used once. Generating a new code invalidates the previous code.
        </p>
        <f:form method="post" action="generateCode" name="generateCode" class="script-sync-inline-form">
          <input type="hidden" name="${h.getCrumbRequestField()}" value="${h.getCrumb(request)}" />
          <button type="submit" class="jenkins-button jenkins-button--primary">Generate enrollment code</button>
        </f:form>
        <p>Setup command (run in the repository root):</p>
        <pre class="script-sync-command">${it.setupCommand}</pre>
        <p class="script-sync-muted">
          The code is shown once. The setup wizard stores the resulting device token
          in a DPAPI-protected file readable only by the current Windows user.
          Up to ${it.deviceLimit} devices are kept; revoking a device takes effect immediately.
        </p>
        <j:choose>
          <j:when test="${empty(it.devices)}">
            <p><em>No devices enrolled yet.</em></p>
          </j:when>
          <j:otherwise>
            <table class="jenkins-table script-sync-table script-sync-devices" width="100%">
              <thead>
                <tr>
                  <th>Name</th><th>Device ID</th><th>Created</th><th>Created by</th>
                  <th>Last used</th><th>Status</th><th>Action</th>
                </tr>
              </thead>
              <tbody>
                <j:forEach var="d" items="${it.devices}">
                  <tr>
                    <td><strong>${d.name}</strong></td>
                    <td><code title="${d.id}">${d.shortId}</code></td>
                    <td>${it.formatTime(d.createdAt)}</td>
                    <td>${d.createdBy}</td>
                    <td>${it.formatLastUsed(d.lastUsedAt)}</td>
                    <td>
                      <j:choose>
                        <j:when test="${d.revoked}">
                          <span class="script-sync-status script-sync-status-dismissed">REVOKED</span><br/>
                          <span class="script-sync-muted">
                            ${it.formatTime(d.revokedAt)}<br/>by ${d.revokedBy}
                          </span>
                        </j:when>
                        <j:otherwise>
                          <span class="script-sync-status script-sync-status-pending">ACTIVE</span>
                        </j:otherwise>
                      </j:choose>
                    </td>
                    <td>
                      <j:if test="${!d.revoked}">
                        <f:form method="post" action="revokeDevice" name="revoke-${d.id}" class="script-sync-inline-form"
                                 data-confirm="Revoke device ${d.name}? The watcher on this device stops working immediately.">
                          <input type="hidden" name="${h.getCrumbRequestField()}" value="${h.getCrumb(request)}" />
                          <input type="hidden" name="deviceId" value="${d.id}" />
                          <button type="submit" class="jenkins-button jenkins-button--danger"
                                  onclick="return confirm(this.form.getAttribute('data-confirm'));">Revoke</button>
                        </f:form>
                      </j:if>
                    </td>
                  </tr>
                </j:forEach>
              </tbody>
            </table>
          </j:otherwise>
        </j:choose>
      </section>
```

- [ ] **Step 5: Append the setup styles to `script-sync.css`**

Append to `pipeline-script-sync/src/main/webapp/css/script-sync.css`:

```css
.script-sync-setup {
  border: 1px solid #d0d7de;
  border-radius: 4px;
  background: #f6f8fa;
  padding: 0.75em 1em 1em;
  margin: 1em 0 1.25em;
}

.script-sync-code {
  display: block;
  margin: 0.75em 0;
  padding: 0.75em 1em;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 1.25em;
  letter-spacing: 0.12em;
  background: #fff;
  border: 1px solid #d0d7de;
  border-radius: 4px;
  user-select: all;
  -webkit-user-select: all;
  overflow-wrap: anywhere;
}

.script-sync-command {
  margin: 0.5em 0 0.75em;
  padding: 0.6em 0.8em;
  font-family: ui-monospace, SFMono-Regular, Consolas, monospace;
  font-size: 12px;
  background: #fff;
  border: 1px solid #d0d7de;
  border-radius: 4px;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.script-sync-devices td,
.script-sync-devices th {
  vertical-align: top;
}

.script-sync-muted {
  color: #57606a;
  font-size: 0.9em;
}
```

- [ ] **Step 6: Run the test to verify it passes**

Run: `mvn -B -Dtest=SyncDashboardSetupUiTest test`
Expected: `Tests run: 1, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.

- [ ] **Step 7: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/index.jelly pipeline-script-sync/src/main/webapp/css/script-sync.css pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/SyncDashboardSetupUiTest.java
git commit -m "feat: show device enrollment section and device table in the dashboard"
```

---

### Task 16: One-time code generation page

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java`
- Create: `pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/GeneratedCode/index.jelly`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/SyncDashboardSetupUiTest.java`

- [ ] **Step 1: Write the failing tests**

Add to `SyncDashboardSetupUiTest.java`:

```java
    @Test
    public void generateCodeRendersCodeOnce() throws Exception {
        JenkinsRule.WebClient admin = adminClient();
        HtmlPage dashboard = admin.goTo("manage/script-sync/");
        HtmlForm form = dashboard.getFormByName("generateCode");
        assertNotNull(form);
        HtmlPage codePage = form.getFirstByXPath(".//button[@type='submit']").click();
        assertEquals(200, codePage.getWebResponse().getStatusCode());

        HtmlElement codeElement = codePage.getFirstByXPath("//code[contains(@class, 'script-sync-code')]");
        assertNotNull("code block must be rendered", codeElement);
        String shown = codeElement.getTextContent().trim();
        assertTrue(shown, shown.matches("[0-9A-HJKMNP-TV-Z]{4}(-[0-9A-HJKMNP-TV-Z]{4}){7}"));
        assertNotNull(codePage.getFirstByXPath("//pre[contains(@class, 'script-sync-command')]"));
        assertNotNull(codePage.getFirstByXPath("//a[contains(@href, '/manage/script-sync/')]"));
        String cacheControl = codePage.getWebResponse().getResponseHeaderValue("Cache-Control");
        assertNotNull(cacheControl);
        assertTrue(cacheControl.contains("no-store"));

        String canonical = shown.replace("-", "");
        EnrollmentCode stored = PluginImpl.get().getEnrollmentCode();
        assertNotNull(stored);
        assertEquals(SyncAuthService.sha256Hex(canonical), stored.getCodeHash());
        assertEquals("admin", stored.getCreatedBy());

        File xmlFile = new File(r.jenkins.getRootDir(), "plugins/pipeline-script-sync.xml");
        assertTrue(xmlFile.isFile());
        String xml = new String(Files.readAllBytes(xmlFile.toPath()), StandardCharsets.UTF_8);
        assertTrue(xml.contains(SyncAuthService.sha256Hex(canonical)));
        assertFalse(xml.contains(canonical));
        assertFalse(xml.contains(shown));
    }

    @Test
    public void generatedCodeCanEnrollDevice() throws Exception {
        JenkinsRule.WebClient admin = adminClient();
        HtmlPage dashboard = admin.goTo("manage/script-sync/");
        HtmlPage codePage = dashboard.getFormByName("generateCode")
                .getFirstByXPath(".//button[@type='submit']").click();
        String shown = codePage.getFirstByXPath("//code[contains(@class, 'script-sync-code')]")
                .getTextContent().trim();

        JenkinsRule.WebClient anon = r.createWebClient();
        anon.setThrowExceptionOnFailingStatusCode(false);
        WebRequest request = new WebRequest(new URL(r.getURL(), "script-sync-api/enroll"), HttpMethod.POST);
        request.setAdditionalHeader("Content-Type", "application/json");
        request.setRequestBody(new JSONObject().element("code", shown)
                .element("deviceName", "WORKSTATION-01").toString());
        WebResponse response = anon.getPage(request).getWebResponse();
        assertEquals(200, response.getStatusCode());
        assertEquals("ENROLLED", JSONObject.fromObject(response.getContentAsString()).getString("status"));

        HtmlPage refreshed = admin.goTo("manage/script-sync/");
        assertNotNull("device row shows active status", refreshed.getFirstByXPath("//span[normalize-space(.)='ACTIVE']"));
        assertNotNull("device row shows device name", refreshed.getFirstByXPath("//td[contains(., 'WORKSTATION-01')]"));
        assertNotNull("active device has a revoke form", refreshed.getFirstByXPath("//form[starts-with(@name, 'revoke-')]"));
        assertNull(refreshed.getFirstByXPath("//*[contains(., 'No devices enrolled yet')]"));
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `mvn -B -Dtest=SyncDashboardSetupUiTest test`
Expected: FAIL. Clicking the form returns a 404 page (`getStatusCode()` is 404) or `codePage` has no `script-sync-code` element.

- [ ] **Step 3: Add `doGenerateCode` and the `GeneratedCode` view to `SyncDashboard.java`**

(a) Add these imports after `import net.sf.json.JSONObject;`:

```java
import org.kohsuke.stapler.ForwardToView;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.HttpResponses;
```

(b) Insert this method immediately after `doPrune`:

```java
    /**
     * POST /manage/script-sync/generateCode — creates a one-time enrollment code
     * and renders it once. The response is marked no-store; the raw code is
     * never persisted or logged.
     */
    @POST
    public HttpResponse doGenerateCode(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncService.checkAdminPermission();
        rsp.setHeader("Cache-Control", "no-store");
        rsp.setHeader("Pragma", "no-cache");
        JSONObject result = SyncAuthService.createEnrollmentCode(SyncService.currentUserId());
        if (!"OK".equals(result.optString("status"))) {
            String message = result.optString("message", "failed to generate enrollment code");
            return HttpResponses.redirectTo(req.getContextPath() + "/manage/" + URL
                    + "/?result=ERROR&message=" + encode(message));
        }
        GeneratedCode view = new GeneratedCode(
                result.getString("code"),
                result.getLong("expiresAt"),
                getJenkinsRootUrl(),
                getSetupCommand());
        return new ForwardToView(view, "index.jelly");
    }
```

(c) Add this static nested class immediately after `ChangeDetail`:

```java
    /** View model for the one-time enrollment code page (GeneratedCode/index.jelly). */
    public static class GeneratedCode {

        private final String code;
        private final long expiresAt;
        private final String jenkinsUrl;
        private final String setupCommand;

        public GeneratedCode(String code, long expiresAt, String jenkinsUrl, String setupCommand) {
            this.code = code;
            this.expiresAt = expiresAt;
            this.jenkinsUrl = jenkinsUrl;
            this.setupCommand = setupCommand;
        }

        public String getCode() {
            return code;
        }

        public long getExpiresAt() {
            return expiresAt;
        }

        public String getJenkinsUrl() {
            return jenkinsUrl;
        }

        public String getSetupCommand() {
            return setupCommand;
        }

        public String formatTime(long epochMillis) {
            return formatTimestamp(epochMillis);
        }
    }
```

- [ ] **Step 4: Create `SyncDashboard/GeneratedCode/index.jelly`**

Create `pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/GeneratedCode/index.jelly`:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<?jelly escape-by-default='true'?>
<j:jelly xmlns:j="jelly:core" xmlns:l="/lib/layout">
  <l:layout title="Script Sync - Enrollment Code" permission="hudson.model.Hudson.ADMINISTER">
    <l:main-panel>
      <link rel="stylesheet" href="${rootURL}/plugin/pipeline-script-sync/css/script-sync.css" />
      <h1>Enrollment code generated</h1>
      <p>
        Enter this code in <code>watcher\setup.ps1</code> when prompted. It is shown
        only once and expires at <strong>${it.formatTime(it.expiresAt)}</strong>.
      </p>
      <code class="script-sync-code">${it.code}</code>
      <h2>Setup command</h2>
      <p>Jenkins URL: <code>${it.jenkinsUrl}</code></p>
      <pre class="script-sync-command">${it.setupCommand}</pre>
      <p class="script-sync-muted">
        The raw code is shown only on this page, is never stored, and expires after
        15 minutes. The setup wizard prompts for the code and device name interactively
        so they stay out of shell history. A new code invalidates the previous code;
        if you navigate away or close this page, generate a new code.
      </p>
      <p><a class="jenkins-button" href="${rootURL}/manage/script-sync/">Back to Script Sync</a></p>
    </l:main-panel>
  </l:layout>
</j:jelly>
```

- [ ] **Step 5: Run the tests to verify they pass**

Run: `mvn -B -Dtest=SyncDashboardSetupUiTest test`
Expected: `Tests run: 3, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.

- [ ] **Step 6: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/GeneratedCode/index.jelly pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/SyncDashboardSetupUiTest.java
git commit -m "feat: render one-time enrollment code and setup command page"
```

---

### Task 17: Dashboard revoke action and existing-dashboard regression

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/SyncDashboardSetupUiTest.java`

- [ ] **Step 1: Write the failing tests**

Add to `SyncDashboardSetupUiTest.java`:

```java
    @Test
    public void revokeButtonRevokesDevice() throws Exception {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JSONObject enrolled = SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1");
        String deviceId = enrolled.getString("deviceId");
        String token = enrolled.getString("token");

        JenkinsRule.WebClient admin = adminClient();
        HtmlPage dashboard = admin.goTo("manage/script-sync/");
        HtmlForm revokeForm = dashboard.getFormByName("revoke-" + deviceId);
        assertNotNull(revokeForm);
        HtmlElement button = revokeForm.getFirstByXPath(".//button[@type='submit']");
        assertNotNull(button);
        HtmlPage after = button.click();
        assertEquals(200, after.getWebResponse().getStatusCode());

        SyncDevice device = PluginImpl.get().findDevice(deviceId);
        assertTrue(device.isRevoked());
        assertEquals("admin", device.getRevokedBy());
        assertTrue(device.getRevokedAt() > 0);

        // Redirected back to the dashboard with the success alert; no revoke form remains.
        assertNotNull(after.getFirstByXPath("//*[contains(@class, 'script-sync-alert-ok')]"));
        assertNull(after.getFormByName("revoke-" + deviceId));
        assertNotNull(after.getFirstByXPath("//span[normalize-space(.)='REVOKED']"));

        // The revoked token is rejected on the next API call.
        JenkinsRule.WebClient anon = r.createWebClient();
        anon.setThrowExceptionOnFailingStatusCode(false);
        WebRequest request = new WebRequest(new URL(r.getURL(), "script-sync-api/jobs"), HttpMethod.GET);
        request.setAdditionalHeader("X-Script-Sync-Token", token);
        WebResponse response = anon.getPage(request).getWebResponse();
        assertEquals(401, response.getStatusCode());
        assertEquals("UNAUTHORIZED", JSONObject.fromObject(response.getContentAsString()).getString("status"));
    }

    @Test
    public void existingDashboardBehaviorStillWorks() throws Exception {
        createJob("demo-ui");
        JSONObject report = SyncService.report("demo-ui", UPDATED, "C:/local/demo-ui.groovy", null, "tester");
        String id = report.getString("id");

        JenkinsRule.WebClient wc = adminClient();
        HtmlPage pending = wc.goTo("manage/script-sync/?status=PENDING");
        assertNotNull(pending.getFirstByXPath("//a[contains(@href, '/manage/script-sync/change/" + id + "/')]"));
        assertNotNull(pending.getFormByName("prune"));
        assertNotNull(pending.getFirstByXPath("//a[contains(@href, '?status=ALL')]"));

        HtmlPage detail = wc.goTo("manage/script-sync/change/" + id + "/");
        assertNotNull(detail.getFirstByXPath("//tr[contains(@class, 'diff-change')]"));
        HtmlForm pushForm = detail.getFormByName("push");
        assertNotNull(pushForm);
        HtmlPage afterPush = pushForm.getFirstByXPath(".//button[@type='submit']").click();
        assertEquals("APPLIED", PluginImpl.get().get(id).getStatus().name());
        assertNotNull(afterPush);
        assertNull("action buttons hidden for terminal changes",
                wc.goTo("manage/script-sync/change/" + id + "/").getFirstByXPath("//form[@name='push']"));

        HtmlPage afterPrune = wc.goTo("manage/script-sync/").getFormByName("prune")
                .getFirstByXPath(".//button[@type='submit']").click();
        assertNotNull(afterPrune);
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

Run: `mvn -B -Dtest=SyncDashboardSetupUiTest test`
Expected: FAIL. `revokeButtonRevokesDevice` receives a 404 after clicking the form (no `doRevokeDevice`), and the device remains active. `existingDashboardBehaviorStillWorks` passes (it is a regression guard).

- [ ] **Step 3: Add `doRevokeDevice` to `SyncDashboard.java`**

Insert immediately after `doGenerateCode`:

```java
    /**
     * POST /manage/script-sync/revokeDevice — revokes one device and redirects
     * back to the dashboard with a result banner.
     */
    @POST
    public void doRevokeDevice(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncService.checkAdminPermission();
        String deviceId = req.getParameter("deviceId");
        PluginImpl store = PluginImpl.get();
        String lookupId = deviceId == null ? null : deviceId.trim();
        SyncDevice before = store == null || lookupId == null || lookupId.isEmpty()
                ? null : store.findDevice(lookupId);
        JSONObject result = SyncAuthService.revoke(deviceId, SyncService.currentUserId());
        if ("REVOKED".equals(result.optString("status"))) {
            String name = before != null ? before.getName() : lookupId;
            String prefix = result.optBoolean("alreadyRevoked", false)
                    ? "Device was already revoked: " : "Device revoked: ";
            redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "OK", prefix + name);
            return;
        }
        String message = result.optString("message", "");
        if (message.isEmpty()) {
            message = "Failed to revoke device";
        }
        redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "ERROR", message);
    }
```

- [ ] **Step 4: Run the tests to verify they pass**

Run: `mvn -B -Dtest=SyncDashboardSetupUiTest test`
Expected: `Tests run: 5, Failures: 0, Errors: 0, Skipped: 0`, `BUILD SUCCESS`.

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/SyncDashboardSetupUiTest.java
git commit -m "feat: revoke devices from the dashboard"
```

---

### Task 18: Watcher device/legacy authentication and API helper

**Files:**
- Modify: `watcher/watcher.ps1`

- [ ] **Step 1: Update the header comment and version**

Replace lines 13–21 of `watcher/watcher.ps1` (the `# Config JSON fields:` block through the `#   RescanSec` line):

```text
# Config JSON fields:
#   JenkinsUrl   e.g. "https://jenkins.example.com/jenkins" (include context path)
#   UserId       Jenkins user id, e.g. "admin"
#   ApiTokenEnv  name of the env var holding the API token (never the token)
#   WatchFolder  folder containing one .groovy file per job
#   JobMap       optional explicit map: { "deploy.groovy": "folder/deploy" }
#                When omitted, file base name == job name.
#   DebounceMs   how long to wait for edits to settle (default 2000)
#   RescanSec    periodic two-way rescan interval (default 30)
```

with:

```text
# Config JSON fields (device token style, recommended):
#   JenkinsUrl   e.g. "https://jenkins.example.com/jenkins" (include context path)
#   WatchFolder  folder containing .groovy files (subfolders are watched recursively)
#   TokenFile    DPAPI-protected device token file created by setup.ps1;
#                a relative path is resolved next to the config file
#   JobMap       optional explicit map: { "team/app/deploy.groovy": "team/app/deploy" }
#                When omitted, the relative path without .groovy is the job name.
#   DebounceMs   how long to wait for edits to settle (default 2000)
#   RescanSec    periodic two-way rescan interval (default 30)
#
# Legacy admin style (still supported):
#   UserId       Jenkins user id with ADMINISTER permission
#   ApiTokenEnv  name of the env var holding the API token (never the token)
```

Then replace:

```powershell
$watcherVersion = '1.0.0'
```

with:

```powershell
$watcherVersion = '2.0.0'
```

- [ ] **Step 2: Replace the configuration/authentication block**

Replace the block from `if (-not $cfg.JenkinsUrl -or -not $cfg.UserId -or -not $cfg.WatchFolder) {` through `$basicAuth = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes($pair))` with:

```powershell
if (-not $cfg.JenkinsUrl -or -not $cfg.WatchFolder) {
    throw 'Config must define JenkinsUrl and WatchFolder.'
}
$jenkinsUrl = ([string]$cfg.JenkinsUrl).TrimEnd('/')
try {
    $parsedUrl = [Uri]$jenkinsUrl
    if (-not $parsedUrl.IsAbsoluteUri -or ($parsedUrl.Scheme -ne 'http' -and $parsedUrl.Scheme -ne 'https')) {
        throw 'invalid URL'
    }
} catch {
    throw "JenkinsUrl is not a valid http/https URL: $jenkinsUrl"
}
$isLocalHost = $parsedUrl.Host -eq 'localhost' -or $parsedUrl.Host -eq '127.0.0.1' -or $parsedUrl.Host -eq '::1'
if ($parsedUrl.Scheme -eq 'http' -and -not $isLocalHost) {
    Write-Host '[warn] JenkinsUrl uses plain HTTP; credentials are sent unencrypted. Use HTTPS for non-local Jenkins.'
}
$watchFolder = [string]$cfg.WatchFolder
if (-not (Test-Path -LiteralPath $watchFolder -PathType Container)) {
    throw "WatchFolder does not exist or is not a folder: $watchFolder"
}
$watchFolder = (Resolve-Path -LiteralPath $watchFolder).Path
$debounceMs = if ($cfg.DebounceMs) { [int]$cfg.DebounceMs } else { 2000 }
$rescanSec = if ($cfg.RescanSec) { [int]$cfg.RescanSec } else { 30 }
$configDir = Split-Path -Parent $configPath
$stateFile = Join-Path $configDir ((Split-Path -Leaf $configPath) + '.state.json')

$authMode = $null
$tokenFile = $null
$token = $null
if ($cfg.TokenFile) {
    $tokenFile = [string]$cfg.TokenFile
    if (-not [IO.Path]::IsPathRooted($tokenFile)) {
        $tokenFile = Join-Path $configDir $tokenFile
    }
    $tokenFile = [IO.Path]::GetFullPath($tokenFile)
    if (-not (Test-Path -LiteralPath $tokenFile)) {
        throw "Token file not found: $tokenFile. Run setup.ps1 to enroll this machine."
    }
    try {
        $cipherText = (Get-Content -LiteralPath $tokenFile -Raw).Trim()
        $secureToken = ConvertTo-SecureString -String $cipherText
        $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureToken)
        try {
            $token = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
        } finally {
            [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
        }
    } catch {
        throw 'The token file cannot be decrypted by this Windows user or on this machine. Run setup.ps1 again to enroll this machine.'
    }
    if (-not $token) {
        throw "Token file is empty: $tokenFile. Run setup.ps1 to enroll this machine."
    }
    if ($cfg.UserId) {
        Write-Host '[warn] TokenFile is set; legacy UserId/ApiTokenEnv fields are ignored.'
    }
    $authHeaders = @{ 'X-Script-Sync-Token' = $token }
    $authMode = 'device token'
} elseif ($cfg.UserId) {
    $userId = [string]$cfg.UserId
    $tokenEnvName = if ($cfg.ApiTokenEnv) { [string]$cfg.ApiTokenEnv } else { 'JENKINS_API_TOKEN' }
    $legacyToken = [Environment]::GetEnvironmentVariable($tokenEnvName)
    if (-not $legacyToken) {
        throw "Environment variable '$tokenEnvName' is not set. Set it to your Jenkins API token."
    }
    $pair = "$($userId):$($legacyToken)"
    $authHeaders = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes($pair)) }
    $authMode = 'legacy Basic'
} else {
    throw 'Config must define either TokenFile (device token style) or UserId + ApiTokenEnv (legacy Basic style).'
}
$script:authHeaders = $authHeaders
```

- [ ] **Step 3: Replace the global state initialization**

Replace:

```powershell
$global:apiFailCount = 0
$global:fileStates = @{}
$global:pendingFiles = [hashtable]::Synchronized(@{})
$global:tempFiles = New-Object System.Collections.ArrayList
$tempDir = Join-Path ([IO.Path]::GetTempPath()) 'pipeline-script-sync'
```

with:

```powershell
$global:apiFailCount = 0
$global:fileStates = @{}
$global:pendingFiles = [hashtable]::Synchronized(@{})
$global:watcherSignals = [hashtable]::Synchronized(@{ overflow = $false })
$global:tempFiles = New-Object System.Collections.ArrayList
$global:startupFiles = New-Object 'System.Collections.Generic.HashSet[string]'
$global:loggedMessages = @{}
$global:authHintShown = $false
$global:reparseWarningShown = $false
$script:lastApiStatus = 0
$script:lastApiError = ''
$tempDir = Join-Path ([IO.Path]::GetTempPath()) 'pipeline-script-sync'
```

- [ ] **Step 4: Replace `Invoke-JenkinsApi`**

Replace the whole existing `Invoke-JenkinsApi` function with:

```powershell
function Invoke-JenkinsApi {
    param(
        [string]$Method,
        [string]$Path,
        [string]$JsonBody,
        [hashtable]$Query
    )
    $url = "$jenkinsUrl/$Path"
    if ($Query) {
        $qs = ($Query.Keys | ForEach-Object { "$_=" + [Uri]::EscapeDataString([string]$Query[$_]) }) -join '&'
        if ($qs) { $url = "$url`?$qs" }
    }
    $script:lastApiStatus = 0
    $script:lastApiError = ''
    try {
        if ($JsonBody) {
            $bodyBytes = [Text.Encoding]::UTF8.GetBytes($JsonBody)
            $result = Invoke-RestMethod -Uri $url -Method $Method -Body $bodyBytes `
                -ContentType 'application/json; charset=utf-8' -Headers $script:authHeaders -TimeoutSec 30
        } else {
            $result = Invoke-RestMethod -Uri $url -Method $Method -Headers $script:authHeaders -TimeoutSec 30
        }
        $global:apiFailCount = 0
        return $result
    } catch {
        $global:apiFailCount = [int]$global:apiFailCount + 1
        $statusCode = 0
        try {
            if ($_.Exception.Response -and $_.Exception.Response.StatusCode) {
                $statusCode = [int]$_.Exception.Response.StatusCode
            }
        } catch {
            $statusCode = 0
        }
        $script:lastApiStatus = $statusCode
        $detail = $null
        if ($_.ErrorDetails -and $_.ErrorDetails.Message) {
            $detail = $_.ErrorDetails.Message
        }
        if (-not $detail) {
            $detail = $_.Exception.Message
        }
        $script:lastApiError = [string]$detail
        Write-Host ("[error] {0} {1} failed (HTTP {2}): {3}" -f $Method, $Path, $statusCode, $detail)
        if ($authMode -eq 'device token' -and ($statusCode -eq 401 -or $statusCode -eq 403) -and -not $global:authHintShown) {
            $global:authHintShown = $true
            Write-Host '[auth] device token rejected (revoked or invalid). Re-run setup.ps1 with a new enrollment code, then restart the watcher.'
        }
        return $null
    }
}
```

- [ ] **Step 5: Validate the script parses**

Run:

```powershell
powershell -NoProfile -Command "$e=$null; [void][System.Management.Automation.Language.Parser]::ParseFile((Resolve-Path 'watcher\watcher.ps1'), [ref]$null, [ref]$e); if ($e.Count -gt 0) { $e | ForEach-Object { $_.Message }; exit 1 }; 'PARSE OK'"
```

Expected: `PARSE OK`.

- [ ] **Step 6: Commit**

```powershell
git add watcher/watcher.ps1
git commit -m "feat: authenticate the watcher with device tokens or legacy Basic auth"
```

---

### Task 19: Recursive walker, relative-path mapping, event normalization, and overflow handling

**Files:**
- Modify: `watcher/watcher.ps1`

- [ ] **Step 1: Replace `Get-JobNameForFile` with mapping and walker helpers**

Replace the entire `Get-JobNameForFile` function (from `function Get-JobNameForFile {` through its closing `}`) with:

```powershell
function Get-RelativePathForFile {
    param([string]$FilePath)
    $full = [IO.Path]::GetFullPath($FilePath)
    $root = [IO.Path]::GetFullPath($watchFolder).TrimEnd('\', '/')
    $rootPrefix = $root + [IO.Path]::DirectorySeparatorChar
    if ($full.StartsWith($rootPrefix, [StringComparison]::OrdinalIgnoreCase)) {
        $rel = $full.Substring($rootPrefix.Length)
    } else {
        $rel = [IO.Path]::GetFileName($full)
    }
    return ($rel.TrimStart('\', '/') -replace '\\', '/')
}

function Get-MappingForFile {
    param([string]$RelativePath)
    $normalized = (([string]$RelativePath) -replace '\\', '/').TrimStart('/')
    $lower = $normalized.ToLowerInvariant()
    $withoutExt = $normalized
    $withoutExtLower = $lower
    if ($lower.EndsWith('.groovy', [StringComparison]::OrdinalIgnoreCase)) {
        $withoutExt = $normalized.Substring(0, $normalized.Length - 7)
        $withoutExtLower = $lower.Substring(0, $lower.Length - 7)
    }
    $derived = $withoutExt
    if ($cfg.JobMap) {
        $entries = @{}
        foreach ($prop in $cfg.JobMap.PSObject.Properties) {
            $key = (([string]$prop.Name) -replace '\\', '/').TrimStart('/')
            while ($key.StartsWith('./')) { $key = $key.Substring(2) }
            $entries[$key.ToLowerInvariant()] = [string]$prop.Value
        }
        $candidates = New-Object System.Collections.ArrayList
        $null = $candidates.Add($lower)
        $null = $candidates.Add($withoutExtLower)
        foreach ($candidate in $candidates) {
            if ($entries.ContainsKey($candidate)) {
                $value = (($entries[$candidate] -replace '\\', '/').Trim()).TrimStart('/')
                if ($value) {
                    return @{ jobName = $value; mapped = $true }
                }
            }
        }
    }
    return @{ jobName = $derived; mapped = $false }
}

function Get-GroovyFiles {
    param([string]$Root)
    $result = New-Object System.Collections.ArrayList
    $pending = New-Object System.Collections.Stack
    $pending.Push($Root)
    while ($pending.Count -gt 0) {
        $dir = [string]$pending.Pop()
        $children = @()
        try {
            $children = @(Get-ChildItem -LiteralPath $dir -Force -ErrorAction SilentlyContinue)
        } catch {
            continue
        }
        foreach ($child in $children) {
            $isReparse = ($child.Attributes -band [IO.FileAttributes]::ReparsePoint) -ne 0
            if ($isReparse) {
                if (-not $global:reparseWarningShown) {
                    $global:reparseWarningShown = $true
                    Write-Host "[warn] skipping reparse point '$($child.FullName)' (junction or symbolic link)."
                }
                continue
            }
            if ($child.PSIsContainer) {
                $pending.Push($child.FullName)
            } elseif ($child.Name.EndsWith('.groovy', [StringComparison]::OrdinalIgnoreCase)) {
                $null = $result.Add($child.FullName)
            }
        }
    }
    return $result
}

function Write-Once {
    param([string]$Key, [string]$Message)
    if (-not $global:loggedMessages.ContainsKey($Key)) {
        $global:loggedMessages[$Key] = $true
        Write-Host $Message
    }
}
```

- [ ] **Step 2: Truncate conflict temp-file prefixes**

In `Show-VsCodeDiff`, replace:

```powershell
    $safeName = ($JobName -replace '[^A-Za-z0-9._-]', '_')
```

with:

```powershell
    $safeName = ($JobName -replace '[^A-Za-z0-9._-]', '_')
    if ($safeName.Length -gt 60) {
        $safeName = $safeName.Substring(0, 60)
    }
```

- [ ] **Step 3: Use the recursive walker for the startup scan and seed the startup set**

Replace:

```powershell
$initialFiles = Get-ChildItem -LiteralPath $watchFolder -Filter '*.groovy' -File -ErrorAction SilentlyContinue
foreach ($f in $initialFiles) {
    try {
        Sync-OneFile -FilePath $f.FullName -IsRescan
    } catch {
        Write-Host "[error] $($_.Exception.Message)"
    }
}
```

with:

```powershell
# Startup set: only files that exist now may be overwritten by -InitialPull.
$initialFiles = @(Get-GroovyFiles -Root $watchFolder)
foreach ($f in $initialFiles) {
    $null = $global:startupFiles.Add([IO.Path]::GetFullPath([string]$f))
}
foreach ($f in $initialFiles) {
    try {
        Sync-OneFile -FilePath ([string]$f)
    } catch {
        Write-Host "[error] $($_.Exception.Message)"
    }
}
```

Also update the comment immediately above that block (the `# Initial pass...` three lines) to:

```powershell
# Initial pass: process every file currently under WatchFolder. First contact
# is decided per file by the saved known hash; local files are never pushed.
```

- [ ] **Step 4: Watch subdirectories and enable the overflow error event**

Replace:

```powershell
$watcher.IncludeSubdirectories = $false
```

with:

```powershell
$watcher.IncludeSubdirectories = $true
```

Then replace the event action block (from `$eventAction = {` through the `Register-ObjectEvent $watcher Renamed ...` line) with:

```powershell
$eventAction = {
    $name = ([string]$Event.SourceEventArgs.Name) -replace '\\', '/'
    $name = $name.TrimStart('/')
    $oldName = $null
    $oldNameProp = $Event.SourceEventArgs.PSObject.Properties['OldName']
    if ($oldNameProp -and $oldNameProp.Value) {
        $oldName = ([string]$oldNameProp.Value) -replace '\\', '/'
        $oldName = $oldName.TrimStart('/')
    }
    $tbl = $Event.MessageData
    [System.Threading.Monitor]::Enter($tbl.SyncRoot)
    try {
        if ($name) { $tbl[$name] = Get-Date }
        if ($oldName -and $oldName -ne $name) { $tbl[$oldName] = Get-Date }
    } finally {
        [System.Threading.Monitor]::Exit($tbl.SyncRoot)
    }
}
Register-ObjectEvent $watcher Changed -SourceIdentifier 'PipelineScriptSync.Changed' `
    -MessageData $global:pendingFiles -Action $eventAction | Out-Null
Register-ObjectEvent $watcher Created -SourceIdentifier 'PipelineScriptSync.Created' `
    -MessageData $global:pendingFiles -Action $eventAction | Out-Null
Register-ObjectEvent $watcher Deleted -SourceIdentifier 'PipelineScriptSync.Deleted' `
    -MessageData $global:pendingFiles -Action $eventAction | Out-Null
Register-ObjectEvent $watcher Renamed -SourceIdentifier 'PipelineScriptSync.Renamed' `
    -MessageData $global:pendingFiles -Action $eventAction | Out-Null

$errorAction = {
    if ($Event.SourceEventArgs.Exception -is [System.IO.InternalBufferOverflowException]) {
        Write-Host '[warn] watcher buffer overflow; scheduling a full rescan'
        $signals = $Event.MessageData
        $signals['overflow'] = $true
    }
}
Register-ObjectEvent $watcher Error -SourceIdentifier 'PipelineScriptSync.Error' `
    -MessageData $global:watcherSignals -Action $errorAction | Out-Null
```

- [ ] **Step 5: Update the running banner**

Replace:

```powershell
Write-Host ''
Write-Host 'Pipeline Script Sync watcher running:'
Write-Host "  Jenkins : $jenkinsUrl"
Write-Host "  Folder  : $watchFolder"
Write-Host "  State   : $stateFile"
Write-Host "  Debounce: ${debounceMs}ms   Rescan: ${rescanSec}s"
Write-Host 'Press Ctrl+C to stop.'
```

with:

```powershell
Write-Host ''
Write-Host 'Pipeline Script Sync watcher running:'
Write-Host "  Jenkins : $jenkinsUrl"
Write-Host "  Auth    : $authMode"
Write-Host "  Folder  : $watchFolder"
Write-Host "  State   : $stateFile"
if ($tokenFile -and $authMode -eq 'device token') {
    Write-Host "  Token   : $tokenFile"
}
Write-Host "  Debounce: ${debounceMs}ms   Rescan: ${rescanSec}s"
Write-Host 'Press Ctrl+C to stop.'
```

- [ ] **Step 6: Resolve relative debounce paths and rescan recursively**

In the main loop, replace:

```powershell
            if ($due) {
                $path = Join-Path $watchFolder $name
                try {
                    Sync-OneFile -FilePath $path
                } catch {
                    Write-Host "[error] $($_.Exception.Message)"
                }
            }
```

with:

```powershell
            if ($due) {
                $path = Join-Path $watchFolder ($name -replace '/', '\')
                try {
                    Sync-OneFile -FilePath $path
                } catch {
                    Write-Host "[error] $($_.Exception.Message)"
                }
            }
```

Then replace:

```powershell
        if (($now - $lastRescan).TotalSeconds -ge $currentRescanSec) {
            $lastRescan = $now
            foreach ($f in (Get-ChildItem -LiteralPath $watchFolder -Filter '*.groovy' -File -ErrorAction SilentlyContinue)) {
                try {
                    Sync-OneFile -FilePath $f.FullName
                } catch {
                    Write-Host "[error] $($_.Exception.Message)"
                }
            }
            $failCount = [int]$global:apiFailCount
```

with:

```powershell
        $overflow = $false
        if ($global:watcherSignals['overflow']) {
            $global:watcherSignals['overflow'] = $false
            $overflow = $true
        }
        if ($overflow -or ($now - $lastRescan).TotalSeconds -ge $currentRescanSec) {
            $lastRescan = $now
            foreach ($f in @(Get-GroovyFiles -Root $watchFolder)) {
                try {
                    Sync-OneFile -FilePath ([string]$f)
                } catch {
                    Write-Host "[error] $($_.Exception.Message)"
                }
            }
            $failCount = [int]$global:apiFailCount
```

Finally, in the `finally` block, replace the source identifier list:

```powershell
    foreach ($id in @('PipelineScriptSync.Changed', 'PipelineScriptSync.Created',
            'PipelineScriptSync.Deleted', 'PipelineScriptSync.Renamed')) {
```

with:

```powershell
    foreach ($id in @('PipelineScriptSync.Changed', 'PipelineScriptSync.Created',
            'PipelineScriptSync.Deleted', 'PipelineScriptSync.Renamed', 'PipelineScriptSync.Error')) {
```

- [ ] **Step 7: Validate the script parses**

Run:

```powershell
powershell -NoProfile -Command "$e=$null; [void][System.Management.Automation.Language.Parser]::ParseFile((Resolve-Path 'watcher\watcher.ps1'), [ref]$null, [ref]$e); if ($e.Count -gt 0) { $e | ForEach-Object { $_.Message }; exit 1 }; 'PARSE OK'"
```

Expected: `PARSE OK`. The script still calls the old `Get-JobNameForFile` inside `Sync-OneFile` until Task 20 rewrites it; do not run the watcher between Task 19 and Task 20.

- [ ] **Step 8: Commit**

```powershell
git add watcher/watcher.ps1
git commit -m "feat: watch subdirectories recursively with relative job mapping"
```

---

### Task 20: Safe first run, `-InitialPull` gating, and relative-path state machine

**Files:**
- Modify: `watcher/watcher.ps1`

- [ ] **Step 1: Rewrite `Open-Conflict`, `Pull-RemoteChange`, `Report-LocalChange`, and `Sync-OneFile`**

Replace the contiguous block that starts at `function Open-Conflict {` and ends at the closing `}` of `Sync-OneFile` (the blank line before the `Load-State` call, which is line 512 of the original file; the `Load-State` function definition near the top is not part of this block) with:

```powershell
function Open-Conflict {
    param([string]$DisplayPath, [string]$FilePath, [string]$JobName, [string]$LocalHash, [string]$RemoteHash, $State)
    if ($State.conflictLocalHash -eq $LocalHash -and $State.conflictRemoteHash -eq $RemoteHash) {
        return
    }
    $pull = Invoke-JenkinsApi -Method Get -Path 'script-sync-api/pull' -Query @{ job = $JobName }
    if (-not $pull) {
        return
    }
    $State.conflictLocalHash = $LocalHash
    $State.conflictRemoteHash = $RemoteHash
    Save-State
    Write-Host "[conflict] both sides changed for '$DisplayPath' (job '$JobName'); opening VS Code diff (once per revision pair)."
    Show-VsCodeDiff -LocalPath $FilePath -RemoteScript ([string]$pull.script) -JobName $JobName
}

function Pull-RemoteChange {
    param([string]$DisplayPath, [string]$FilePath, [string]$JobName, $State)
    $pull = Invoke-JenkinsApi -Method Get -Path 'script-sync-api/pull' -Query @{ job = $JobName }
    if (-not $pull) {
        return
    }
    Write-Host "[pull] remote change for job '$JobName' -> updating local file '$DisplayPath'."
    $hadBom = Test-Utf8Bom $FilePath
    Write-TextFilePreserveEncoding -Path $FilePath -Text ([string]$pull.script) -HadBom $hadBom
    $newHash = if ($pull.scriptHash) { [string]$pull.scriptHash } else { Get-ScriptHash ([string]$pull.script) }
    $State.known = $newHash
    Clear-PendingFields $State
    $State.dismissedHash = $null
    $State.conflictLocalHash = $null
    $State.conflictRemoteHash = $null
    Save-State
}

function Report-LocalChange {
    param([string]$DisplayPath, [string]$JobName, [string]$LocalScript, [string]$FilePath, [string]$LocalHash,
        [string]$RemoteHash, $State)
    Write-Host "[report] $DisplayPath -> job '$JobName'; reporting local change."
    $body = @{
        jobFullName = $JobName
        script      = $LocalScript
        localPath   = $FilePath
        note        = 'reported by watcher'
    } | ConvertTo-Json -Depth 3
    $res = Invoke-JenkinsApi -Method Post -Path 'script-sync-api/report' -JsonBody $body
    if (-not $res) {
        return
    }
    Write-Host ("  -> {0} (id={1})" -f $res.status, $res.id)
    if ($res.status -eq 'REPORTED') {
        # Keep the Jenkins base hash as "known" and track the pending proposal
        # separately so a rescan does not pull the old script over local edits.
        $State.known = $RemoteHash
        $State.pendingProposedHash = $LocalHash
        $State.pendingId = [string]$res.id
        $State.pendingBaseHash = $RemoteHash
        $State.dismissedHash = $null
        Save-State
    } elseif ($res.status -eq 'UNCHANGED') {
        $State.known = $LocalHash
        Clear-PendingFields $State
        $State.dismissedHash = $null
        Save-State
    }
}

function Report-FirstContact {
    param([string]$DisplayPath, [string]$JobName, [string]$LocalScript, [string]$FilePath,
        [string]$LocalHash, [string]$RemoteHash, $State)
    $body = @{
        jobFullName = $JobName
        script      = $LocalScript
        localPath   = $FilePath
        note        = 'reported by watcher'
    } | ConvertTo-Json -Depth 3
    $res = Invoke-JenkinsApi -Method Post -Path 'script-sync-api/report' -JsonBody $body
    if (-not $res) {
        $code = [int]$script:lastApiStatus
        if ($code -ne 401 -and $code -ne 403) {
            Write-Once -Key ("error|" + $FilePath + "|firstreport|" + $code) `
                -Message "[error] initial report for '$DisplayPath' -> job '$JobName' failed (HTTP $code); will retry on rescan."
        }
        return
    }
    $status = [string]$res.status
    if ($status -eq 'REPORTED') {
        $State.known = $RemoteHash
        $State.pendingProposedHash = $LocalHash
        $State.pendingId = [string]$res.id
        $State.pendingBaseHash = $RemoteHash
        $State.dismissedHash = $null
        Save-State
        Write-Host "[report] initial difference for '$DisplayPath' -> job '$JobName'; waiting for review."
    } elseif ($status -eq 'UNCHANGED') {
        $State.known = $LocalHash
        Clear-PendingFields $State
        $State.dismissedHash = $null
        Save-State
        Write-Once -Key ("seed|" + $FilePath) `
            -Message "[seed] '$DisplayPath' matches job '$JobName'; no action."
    } elseif ($status -eq 'JOB_NOT_FOUND') {
        Write-Once -Key ("skip|" + $FilePath + "|missing") `
            -Message "[skip] job '$JobName' does not exist on Jenkins; not creating it."
    } elseif ($status -eq 'UNSUPPORTED') {
        Write-Once -Key ("skip|" + $FilePath + "|noninline") `
            -Message "[skip] job '$JobName' is not inline"
    } elseif ($status -eq 'UNAUTHORIZED' -or $status -eq 'FORBIDDEN') {
        # Invoke-JenkinsApi already logged the one-time auth hint.
    } else {
        Write-Once -Key ("error|" + $FilePath + "|firstreport|" + $status) `
            -Message "[error] initial report for '$DisplayPath' -> job '$JobName' failed: $status; will retry on rescan."
    }
}

function Sync-OneFile {
    param([string]$FilePath)

    $fullPath = [IO.Path]::GetFullPath($FilePath)
    $fileName = [IO.Path]::GetFileName($fullPath)
    if (-not $fileName.EndsWith('.groovy', [StringComparison]::OrdinalIgnoreCase)) {
        return
    }
    $stateKey = $fullPath
    $relativePath = Get-RelativePathForFile $fullPath
    $mapping = Get-MappingForFile $relativePath
    $jobName = [string]$mapping.jobName
    $baseName = [IO.Path]::GetFileNameWithoutExtension($fileName)
    if ($jobName -ne $baseName) {
        Write-Once -Key ("map|" + $fullPath) -Message "[map] '$relativePath' -> job '$jobName'."
    }
    if (-not (Test-Path -LiteralPath $fullPath)) {
        Write-Host "[deleted] local file '$relativePath' no longer exists; dropping saved state."
        $null = $global:startupFiles.Remove($stateKey)
        if ($global:fileStates.ContainsKey($stateKey)) {
            $global:fileStates.Remove($stateKey)
            Save-State
        }
        return
    }
    try {
        $localScript = Read-TextFileWithRetry $fullPath
    } catch {
        Write-Host "[warn] Could not read '$relativePath' (file locked?): $($_.Exception.Message)"
        return
    }
    if ([string]::IsNullOrWhiteSpace($localScript)) {
        Write-Host "[skip] '$relativePath' is empty; ignoring until it has content."
        return
    }
    $localHash = Get-ScriptHash $localScript
    $state = Get-FileState $stateKey

    $status = Invoke-JenkinsApi -Method Get -Path 'script-sync-api/status' -Query @{ job = $jobName }
    if (-not $status) {
        $statusCode = [int]$script:lastApiStatus
        if ($statusCode -eq 404) {
            Write-Once -Key ("skip|" + $fullPath + "|missing") `
                -Message "[skip] job '$jobName' does not exist on Jenkins; not creating it."
        } elseif ($statusCode -ne 401 -and $statusCode -ne 403) {
            Write-Once -Key ("error|" + $fullPath + "|status|" + $statusCode) `
                -Message "[error] could not read status for job '$jobName' (HTTP $statusCode); will retry on rescan."
        }
        return
    }
    if ([string]$status.definitionType -ne 'inline') {
        Write-Once -Key ("skip|" + $fullPath + "|noninline") `
            -Message "[skip] job '$jobName' is not inline"
        return
    }
    $remoteHash = [string]$status.scriptHash
    $actionable = @()
    if ($status.actionableChanges) {
        $actionable = @($status.actionableChanges)
    }

    # 1) Already in sync.
    if ($remoteHash -eq $localHash) {
        $firstMatch = (-not $state.known)
        $changed = $false
        if ($state.known -ne $localHash) { $state.known = $localHash; $changed = $true }
        if ($state.pendingProposedHash -or $state.dismissedHash -or $state.conflictLocalHash) {
            Clear-PendingFields $state
            $state.dismissedHash = $null
            $state.conflictLocalHash = $null
            $state.conflictRemoteHash = $null
            $changed = $true
        }
        if ($changed) { Save-State }
        if ($firstMatch) {
            Write-Once -Key ("seed|" + $fullPath) `
                -Message "[seed] '$relativePath' already matches job '$jobName'; no action."
        }
        return
    }

    # 2) Waiting for review on Jenkins (never pull over pending local edits).
    if ($state.pendingProposedHash) {
        $match = $null
        foreach ($c in $actionable) {
            if ([string]$c.proposedHash -eq [string]$state.pendingProposedHash) {
                $match = $c
                break
            }
        }
        if ($match) {
            if ($state.pendingBaseHash -and $remoteHash -ne [string]$state.pendingBaseHash) {
                Clear-PendingFields $state
                Open-Conflict -DisplayPath $relativePath -FilePath $fullPath -JobName $jobName `
                    -LocalHash $localHash -RemoteHash $remoteHash -State $state
            } else {
                Write-Host "[wait] '$relativePath' (job '$jobName') has pending change id=$($state.pendingId); waiting for review on Jenkins."
            }
            return
        }
        # Change is no longer actionable (dismissed/removed). Keep local file.
        Clear-PendingFields $state
        $state.dismissedHash = $localHash
        Save-State
        Write-Host "[dismissed] pending change for '$relativePath' (job '$jobName') is no longer active; keeping local file."
        return
    }

    # 3) Local edit was dismissed earlier: do not auto-pull/report until it changes.
    if ($state.dismissedHash) {
        if ($state.dismissedHash -eq $localHash) {
            if ($state.known -and $remoteHash -eq $state.known) {
                return
            }
            Open-Conflict -DisplayPath $relativePath -FilePath $fullPath -JobName $jobName `
                -LocalHash $localHash -RemoteHash $remoteHash -State $state
        } else {
            $state.dismissedHash = $null
            Save-State
        }
        return
    }

    # 4) Conflict resolution detection: user edited local file after conflict diff.
    if ($state.conflictLocalHash) {
        if ($localHash -ne $state.conflictLocalHash -and $remoteHash -eq $state.conflictRemoteHash) {
            # Local was edited to resolve the conflict: adopt current remote as base.
            $state.known = $remoteHash
            $state.conflictLocalHash = $null
            $state.conflictRemoteHash = $null
            Save-State
        } elseif ($localHash -eq $state.conflictLocalHash -and $remoteHash -eq $state.conflictRemoteHash) {
            return
        } else {
            $state.conflictLocalHash = $null
            $state.conflictRemoteHash = $null
            Save-State
        }
    }

    $known = $state.known

    # 5) First contact: the job exists and is inline, and the hashes differ.
    #    -InitialPull applies only to files present at watcher startup.
    if (-not $known) {
        if ($InitialPull -and $global:startupFiles.Contains($fullPath)) {
            $pull = Invoke-JenkinsApi -Method Get -Path 'script-sync-api/pull' -Query @{ job = $jobName }
            if (-not $pull) {
                $pullCode = [int]$script:lastApiStatus
                if ($pullCode -ne 401 -and $pullCode -ne 403) {
                    Write-Once -Key ("error|" + $fullPath + "|initialpull|" + $pullCode) `
                        -Message "[error] initial pull of '$relativePath' from job '$jobName' failed (HTTP $pullCode); will retry on rescan."
                }
                return
            }
            Write-Host "[pull] initial sync of '$relativePath' from job '$jobName'."
            $hadBom = Test-Utf8Bom $fullPath
            Write-TextFilePreserveEncoding -Path $fullPath -Text ([string]$pull.script) -HadBom $hadBom
            $state.known = if ($pull.scriptHash) { [string]$pull.scriptHash } else { Get-ScriptHash ([string]$pull.script) }
            Clear-PendingFields $state
            $state.dismissedHash = $null
            $state.conflictLocalHash = $null
            $state.conflictRemoteHash = $null
            Save-State
            return
        }
        Report-FirstContact -DisplayPath $relativePath -JobName $jobName -LocalScript $localScript `
            -FilePath $fullPath -LocalHash $localHash -RemoteHash $remoteHash -State $state
        return
    }

    # 6) Normal two-way state machine.
    if ($remoteHash -ne $known -and $localHash -eq $known) {
        Pull-RemoteChange -DisplayPath $relativePath -FilePath $fullPath -JobName $jobName -State $state
        return
    }
    if ($remoteHash -eq $known -and $localHash -ne $known) {
        Report-LocalChange -DisplayPath $relativePath -JobName $jobName -LocalScript $localScript `
            -FilePath $fullPath -LocalHash $localHash -RemoteHash $remoteHash -State $state
        return
    }
    if ($remoteHash -ne $known -and $localHash -ne $known) {
        Open-Conflict -DisplayPath $relativePath -FilePath $fullPath -JobName $jobName `
            -LocalHash $localHash -RemoteHash $remoteHash -State $state
        return
    }
    # Known hash changed remotely or locally in an unexpected way: resync base.
    if ($remoteHash -eq $localHash) {
        $state.known = $localHash
        Save-State
    }
}
```

- [ ] **Step 2: Verify the watcher no longer references push or `Get-JobNameForFile`**

Run:

```powershell
Select-String -Path 'watcher\watcher.ps1' -Pattern 'script-sync-api/push|Get-JobNameForFile|-IsRescan'
```

Expected: no output (exit code 1 from `Select-String` is normal when there are no matches).

- [ ] **Step 3: Validate the script parses**

Run:

```powershell
powershell -NoProfile -Command "$e=$null; [void][System.Management.Automation.Language.Parser]::ParseFile((Resolve-Path 'watcher\watcher.ps1'), [ref]$null, [ref]$e); if ($e.Count -gt 0) { $e | ForEach-Object { $_.Message }; exit 1 }; 'PARSE OK'"
```

Expected: `PARSE OK`.

- [ ] **Step 4: Commit**

```powershell
git add watcher/watcher.ps1
git commit -m "feat: seed or report on first contact and never push from the watcher"
```

---

### Task 21: Replace `watcher/config.sample.json` with the 2.0.0 device-token format

**Files:**
- Modify: `watcher/config.sample.json`

- [ ] **Step 1: Replace the file content**

Replace all of `watcher/config.sample.json` with:

```json
{
  "JenkinsUrl": "http://localhost:8080/jenkins",
  "WatchFolder": "C:\\work\\pipeline-scripts",
  "TokenFile": "config.json.token",
  "JobMap": {
    "team/app/deploy.groovy": "team/app/deploy",
    "deploy.groovy": "folder/deploy-job"
  },
  "DebounceMs": 2000,
  "RescanSec": 30
}
```

- [ ] **Step 2: Validate the JSON parses**

Run:

```powershell
$j = Get-Content -LiteralPath 'watcher\config.sample.json' -Raw | ConvertFrom-Json; if (-not $j.TokenFile -or -not $j.JobMap.'team/app/deploy.groovy') { throw 'sample is missing 2.0.0 fields' }; 'SAMPLE OK'
```

Expected: `SAMPLE OK`.

- [ ] **Step 3: Commit**

```powershell
git add watcher/config.sample.json
git commit -m "docs: switch watcher config sample to device-token style"
```

---

### Task 22: Add `watcher/setup.ps1` enrollment wizard

**Files:**
- Create: `watcher/setup.ps1`

- [ ] **Step 1: Create `watcher/setup.ps1`**

Create `watcher/setup.ps1` with exactly this content (UTF-8 without BOM, CRLF line endings are fine):

```powershell
# =====================================================================
# Pipeline Script Sync - device enrollment wizard
# Generates a one-time code in Jenkins (Manage Jenkins > Script Sync),
# enrolls this Windows workstation, stores the device token with Windows
# DPAPI (current user, current machine), tests the token, and writes a
# 2.0.0-style watcher config. Requires Windows PowerShell 5.1+.
#
# Usage:
#   powershell -ExecutionPolicy Bypass -File .\watcher\setup.ps1 -JenkinsUrl "https://jenkins.example.com/jenkins"
#   powershell -ExecutionPolicy Bypass -File .\watcher\setup.ps1 -JenkinsUrl "..." -WatchFolder "C:\work\scripts" -DeviceName "WORKSTATION-01"
#
# The enrollment code is never accepted as a parameter and is never written
# to disk or printed. The device token is never printed.
# =====================================================================
[CmdletBinding()]
param(
    [string]$JenkinsUrl,
    [string]$WatchFolder,
    [string]$DeviceName,
    [string]$Config,
    [switch]$Force
)

$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

function Stop-WithError {
    param([string]$Message)
    Write-Host "[error] $Message"
    exit 1
}

function Resolve-FullPath {
    param([string]$Path)
    if ([IO.Path]::IsPathRooted($Path)) {
        return [IO.Path]::GetFullPath($Path)
    }
    return [IO.Path]::GetFullPath((Join-Path (Get-Location).Path $Path))
}

function Invoke-SetupHttp {
    param(
        [string]$Method,
        [string]$Url,
        [string]$JsonBody,
        [hashtable]$Headers
    )
    try {
        $params = @{
            Uri             = $Url
            Method          = $Method
            UseBasicParsing = $true
            TimeoutSec      = 30
            ErrorAction     = 'Stop'
        }
        if ($Headers) { $params['Headers'] = $Headers }
        if ($JsonBody) {
            $params['ContentType'] = 'application/json; charset=utf-8'
            $params['Body'] = [Text.Encoding]::UTF8.GetBytes($JsonBody)
        }
        $response = Invoke-WebRequest @params
        return @{ ok = $true; status = [int]$response.StatusCode; body = [string]$response.Content; err = $null }
    } catch {
        $errorMessage = $_.Exception.Message
        $status = 0
        $body = ''
        try {
            if ($_.Exception.Response) {
                $status = [int]$_.Exception.Response.StatusCode
                $stream = $_.Exception.Response.GetResponseStream()
                if ($stream) {
                    $reader = New-Object System.IO.StreamReader($stream)
                    try { $body = $reader.ReadToEnd() } finally { $reader.Dispose() }
                }
            }
        } catch {
            # Keep the original transport error.
        }
        if (-not $body -and $_.ErrorDetails -and $_.ErrorDetails.Message) {
            $body = [string]$_.ErrorDetails.Message
        }
        return @{ ok = $false; status = $status; body = $body; err = $errorMessage }
    }
}

# 1) Validate URL, watch folder, device name, and the config path.
if (-not $JenkinsUrl) {
    $JenkinsUrl = Read-Host 'Jenkins URL including context path (for example https://jenkins.example.com/jenkins)'
}
$JenkinsUrl = ([string]$JenkinsUrl).Trim().TrimEnd('/')
$parsedUrl = $null
if (-not [Uri]::TryCreate($JenkinsUrl, [UriKind]::Absolute, [ref]$parsedUrl) -or
        ($parsedUrl.Scheme -ne 'http' -and $parsedUrl.Scheme -ne 'https')) {
    Stop-WithError "JenkinsUrl must be an absolute http or https URL: $JenkinsUrl"
}
$isLocalHost = $parsedUrl.Host -eq 'localhost' -or $parsedUrl.Host -eq '127.0.0.1' -or $parsedUrl.Host -eq '::1'
if ($parsedUrl.Scheme -eq 'http' -and -not $isLocalHost) {
    Write-Host '[warn] JenkinsUrl uses plain HTTP; the device token travels unencrypted. Use HTTPS for non-local Jenkins.'
}

if (-not $WatchFolder) {
    $WatchFolder = Read-Host 'Watch folder (existing folder containing .groovy pipeline scripts)'
}
$WatchFolder = ([string]$WatchFolder).Trim()
if (-not $WatchFolder -or -not (Test-Path -LiteralPath $WatchFolder -PathType Container)) {
    Stop-WithError "WatchFolder does not exist or is not a directory: $WatchFolder"
}
$WatchFolder = (Resolve-Path -LiteralPath $WatchFolder).Path

if (-not $DeviceName) {
    $DeviceName = Read-Host "Device name [$env:COMPUTERNAME]"
    if (-not $DeviceName -or -not ([string]$DeviceName).Trim()) {
        $DeviceName = $env:COMPUTERNAME
    }
}
$DeviceName = ([string]$DeviceName).Trim()
if ($DeviceName.Length -lt 1 -or $DeviceName.Length -gt 128 -or ($DeviceName -match '[\x00-\x1F\x7F]')) {
    Stop-WithError 'The device name must be 1 to 128 characters and contain no control characters.'
}

if (-not $Config) {
    $Config = Join-Path $PSScriptRoot 'config.json'
}
$configPath = Resolve-FullPath $Config
$tokenFile = $configPath + '.token'

# 2) Existing-config confirmation happens before any enrollment request.
$existingConfig = $null
if (Test-Path -LiteralPath $configPath -PathType Leaf) {
    if (-not $Force) {
        $answer = Read-Host 'The config file exists. Replace it? A backup will be saved beside it [y/N]'
        $answerNorm = ''
        if ($answer) { $answerNorm = ([string]$answer).Trim().ToLowerInvariant() }
        if ($answerNorm -ne 'y' -and $answerNorm -ne 'yes') {
            Write-Host 'Aborted; no changes were made.'
            exit 1
        }
    }
    try {
        $existingConfig = Get-Content -LiteralPath $configPath -Raw | ConvertFrom-Json
    } catch {
        Write-Host "[warn] Existing config could not be parsed; its settings will not be copied: $($_.Exception.Message)"
        $existingConfig = $null
    }
}

# Prompt for the code with a SecureString and clear the unmanaged buffer.
$secureCode = Read-Host 'Enrollment code' -AsSecureString
$bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secureCode)
try {
    $plainCode = [Runtime.InteropServices.Marshal]::PtrToStringBSTR($bstr)
} finally {
    [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
    $secureCode = $null
}
$code = (($plainCode -replace '[\s-]', '')).ToUpperInvariant()
$plainCode = $null
if ($code -notmatch '^[0-9A-HJKMNP-TV-Z]{32}$') {
    Stop-WithError 'The enrollment code must be 32 Crockford Base32 characters (letters and digits, excluding I, L, O, and U), optionally separated by dashes.'
}

# 3) Enroll (no authentication header; the one-time code is the credential).
$enrollBody = @{ code = $code; deviceName = $DeviceName } | ConvertTo-Json -Depth 3 -Compress
$code = $null
$enroll = Invoke-SetupHttp -Method 'POST' -Url "$JenkinsUrl/script-sync-api/enroll" -JsonBody $enrollBody
if (-not $enroll.ok) {
    $status = $enroll.status
    if ($status -eq 0) {
        Stop-WithError "Cannot reach Jenkins at the configured URL: $($enroll.err). Check the URL, VPN, and certificate trust."
    }
    if ($status -eq 401) {
        Stop-WithError 'The enrollment code is invalid, expired, or already used. Generate a new code in Manage Jenkins -> Script Sync.'
    }
    if ($status -eq 409) {
        Stop-WithError 'The Jenkins device limit has been reached. Revoke unused devices and generate a new code.'
    }
    if ($status -eq 429) {
        Stop-WithError 'Too many failed enrollment attempts. Wait one minute and try again.'
    }
    if ($status -eq 403) {
        Stop-WithError 'Jenkins rejected the enrollment request. Check reverse-proxy rules and CSRF settings.'
    }
    $isHtml = ($enroll.body -and $enroll.body.TrimStart().StartsWith('<'))
    if ($status -eq 404 -or $isHtml) {
        Stop-WithError 'Jenkins did not find the Script Sync API at the configured URL. Check that JenkinsUrl includes the context path (for example /jenkins) and that plugin 2.0.0 is installed.'
    }
    $apiStatus = ''
    try {
        $parsedError = $enroll.body | ConvertFrom-Json
        if ($parsedError -and $parsedError.status) { $apiStatus = [string]$parsedError.status }
    } catch {
    }
    if ($apiStatus) {
        Stop-WithError "Enrollment failed (HTTP $status, $apiStatus)."
    }
    Stop-WithError "Enrollment failed (HTTP $status)."
}

# 4) Parse the success response; never print the token.
if ($enroll.body -and $enroll.body.TrimStart().StartsWith('<')) {
    Stop-WithError 'Jenkins did not find the Script Sync API at the configured URL. Check that JenkinsUrl includes the context path (for example /jenkins) and that plugin 2.0.0 is installed.'
}
$enrolled = $null
try {
    $enrolled = $enroll.body | ConvertFrom-Json
} catch {
    Stop-WithError 'Jenkins returned an unexpected enrollment response. Check that plugin 2.0.0 is installed.'
}
$token = ''
$deviceId = ''
$returnedName = ''
if ($enrolled) {
    if ($enrolled.token) { $token = [string]$enrolled.token }
    if ($enrolled.deviceId) { $deviceId = [string]$enrolled.deviceId }
    if ($enrolled.deviceName) { $returnedName = [string]$enrolled.deviceName }
}
if (-not $token -or -not $deviceId -or -not $returnedName) {
    Stop-WithError 'Jenkins returned an incomplete enrollment response. Check that plugin 2.0.0 is installed.'
}

# 5) Test the token before writing any local files.
$jobsResult = Invoke-SetupHttp -Method 'GET' -Url "$JenkinsUrl/script-sync-api/jobs" -Headers @{ 'X-Script-Sync-Token' = $token }
if (-not $jobsResult.ok) {
    if ($jobsResult.status -eq 401) {
        Stop-WithError 'The new device token was rejected. The device may have been revoked. Generate a new code and run setup again.'
    }
    if ($jobsResult.status -eq 0) {
        Stop-WithError "Cannot reach Jenkins at the configured URL: $($jobsResult.err). Check the URL, VPN, and certificate trust."
    }
    if ($jobsResult.status -eq 403) {
        Stop-WithError 'Jenkins rejected the enrollment request. Check reverse-proxy rules and CSRF settings.'
    }
    $isHtmlJobs = ($jobsResult.body -and $jobsResult.body.TrimStart().StartsWith('<'))
    if ($jobsResult.status -eq 404 -or $isHtmlJobs) {
        Stop-WithError 'Jenkins did not find the Script Sync API at the configured URL. Check that JenkinsUrl includes the context path (for example /jenkins) and that plugin 2.0.0 is installed.'
    }
    Stop-WithError "Token test failed (HTTP $($jobsResult.status))."
}
$jobsParsed = $null
try {
    $jobsParsed = $jobsResult.body | ConvertFrom-Json
} catch {
    Stop-WithError 'Jenkins returned an unexpected API response. Check that JenkinsUrl includes the context path and that plugin 2.0.0 is installed.'
}
if ($null -eq $jobsParsed -or $null -eq $jobsParsed.PSObject.Properties['jobs']) {
    Stop-WithError 'Jenkins did not return a jobs list. Check that JenkinsUrl includes the context path and that plugin 2.0.0 is installed.'
}

# 6-8) Back up existing files, encrypt the token with DPAPI, write the token
#      file and the new-style config. A failure here leaves an enrolled device
#      on Jenkins, so print its id and instruct the admin to revoke it.
$timestamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$configBackup = $null
$tokenBackup = $null
$tokenExisted = Test-Path -LiteralPath $tokenFile -PathType Leaf
$wroteToken = $false
try {
    if (Test-Path -LiteralPath $configPath -PathType Leaf) {
        $configBackup = $configPath + '.bak-' + $timestamp
        Copy-Item -LiteralPath $configPath -Destination $configBackup -Force
    }
    if ($tokenExisted) {
        $tokenBackup = $tokenFile + '.bak-' + $timestamp
        Copy-Item -LiteralPath $tokenFile -Destination $tokenBackup -Force
    }
    $secureToken = ConvertTo-SecureString -String $token -AsPlainText -Force
    $cipherText = ConvertFrom-SecureString -SecureString $secureToken
    [IO.File]::WriteAllText($tokenFile, $cipherText, [Text.Encoding]::ASCII)
    $wroteToken = $true

    $newConfig = [ordered]@{
        JenkinsUrl  = $JenkinsUrl
        WatchFolder = $WatchFolder
        TokenFile   = $tokenFile
    }
    if ($existingConfig) {
        $jobMapProp = $existingConfig.PSObject.Properties['JobMap']
        if ($jobMapProp -and $null -ne $jobMapProp.Value) {
            $newConfig['JobMap'] = $jobMapProp.Value
        }
        $debounceProp = $existingConfig.PSObject.Properties['DebounceMs']
        if ($debounceProp -and $null -ne $debounceProp.Value) {
            $newConfig['DebounceMs'] = $debounceProp.Value
        }
        $rescanProp = $existingConfig.PSObject.Properties['RescanSec']
        if ($rescanProp -and $null -ne $rescanProp.Value) {
            $newConfig['RescanSec'] = $rescanProp.Value
        }
    }
    $configJson = $newConfig | ConvertTo-Json -Depth 6
    [IO.File]::WriteAllText($configPath, $configJson, (New-Object System.Text.UTF8Encoding($false)))
} catch {
    if ($wroteToken -and -not $tokenExisted -and (Test-Path -LiteralPath $tokenFile -PathType Leaf)) {
        try { Remove-Item -LiteralPath $tokenFile -Force -ErrorAction SilentlyContinue } catch { }
    }
    Write-Host "[error] Failed to write setup files: $($_.Exception.Message)"
    Write-Host "[action] Device '$returnedName' (id $deviceId) was enrolled on Jenkins but this machine is not configured."
    Write-Host "[action] Revoke device id $deviceId in Manage Jenkins -> Script Sync, then run setup.ps1 again."
    exit 1
}

# 9-10) Summary, next command, and security notes.
if ($existingConfig) {
    $hadLegacy = $false
    foreach ($legacyName in @('UserId', 'ApiTokenEnv')) {
        $legacyProp = $existingConfig.PSObject.Properties[$legacyName]
        if ($legacyProp -and $null -ne $legacyProp.Value) { $hadLegacy = $true }
    }
    if ($hadLegacy) {
        Write-Host '[note] The new config uses a device token; legacy UserId/ApiTokenEnv fields are not copied. The previous file is preserved in the backup.'
    }
}

Write-Host ''
Write-Host 'Device enrollment complete.'
Write-Host "  Device name  : $returnedName"
Write-Host "  Device ID    : $deviceId"
Write-Host "  Token file   : $tokenFile"
Write-Host "  Config file  : $configPath"
if ($configBackup) { Write-Host "  Config backup: $configBackup" }
if ($tokenBackup) { Write-Host "  Token backup : $tokenBackup" }
Write-Host ''
Write-Host 'Next command:'
Write-Host "powershell -ExecutionPolicy Bypass -File .\watcher\watcher.ps1 -Config `"$configPath`""
Write-Host ''
Write-Host '[note] The token file is protected by Windows DPAPI for the current Windows user on this machine and is not portable.'
Write-Host '[note] Do not copy or commit the token file. Store the config and token outside shared or cloud-synced folders.'
Write-Host '[note] If this run replaced an existing setup, revoke the old device in Manage Jenkins -> Script Sync.'
exit 0
```

- [ ] **Step 2: Validate the script parses and exposes no code parameter**

Run:

```powershell
powershell -NoProfile -Command "$e=$null; [void][System.Management.Automation.Language.Parser]::ParseFile((Resolve-Path 'watcher\setup.ps1'), [ref]$null, [ref]$e); if ($e.Count -gt 0) { $e | ForEach-Object { $_.Message }; exit 1 }; 'PARSE OK'"
$ast = [System.Management.Automation.Language.Parser]::ParseFile((Resolve-Path 'watcher\setup.ps1'), [ref]$null, [ref]$null)
($ast.ParamBlock.Parameters | ForEach-Object { $_.Name.VariablePath.UserPath }) -join ','
Select-String -Path 'watcher\setup.ps1' -Pattern '\$Code\b' -CaseSensitive
```

Expected: first command prints `PARSE OK`; second command prints exactly `JenkinsUrl,WatchFolder,DeviceName,Config,Force`; third command prints nothing.

- [ ] **Step 3: Commit**

```powershell
git add watcher/setup.ps1
git commit -m "feat: add interactive device enrollment wizard for Windows"
```

---

### Task 23: Bump the plugin version to 2.0.0 and extend `.gitignore`

**Files:**
- Modify: `pipeline-script-sync/pom.xml`
- Modify: `.gitignore`

- [ ] **Step 1: Bump `<changelist>`**

In `pipeline-script-sync/pom.xml`, replace:

```xml
    <changelist>1.0.0</changelist>
```

with:

```xml
    <changelist>2.0.0</changelist>
```

- [ ] **Step 2: Ignore watcher state and backup files**

In `.gitignore`, replace:

```gitignore
# Local configuration and secrets
watcher/config.json
.env
*.secret
*.token
```

with:

```gitignore
# Local configuration and secrets
watcher/config.json
watcher/config.json.state.json
watcher/config.json.bak-*
watcher/*.token.bak-*
.env
*.secret
*.token
```

- [ ] **Step 3: Confirm `build.ps1` resolves the new version**

Run:

```powershell
[xml]$pom = Get-Content -LiteralPath 'pipeline-script-sync\pom.xml' -Raw
$version = [string]$pom.project.properties.changelist
if ($version -ne '2.0.0') { throw "unexpected version: $version" }
$version
```

Expected: `2.0.0`.

- [ ] **Step 4: Commit**

```powershell
git add pipeline-script-sync/pom.xml .gitignore
git commit -m "chore: bump plugin version to 2.0.0 and ignore watcher state/backups"
```

---

### Task 24: Build 2.0.0 HPI, verify the 1.0.0 artifact is preserved, and run the full test suite

**Files:**
- Create (generated): `dist/pipeline-script-sync-2.0.0.hpi`
- Create (generated, ignored): `pipeline-script-sync/target/pipeline-script-sync-2.0.0.hpi`

- [ ] **Step 1: Run the full Maven test suite**

Run in `pipeline-script-sync/` (load the local toolchain helper first when `java`/`mvn` are not on `PATH`):

```powershell
if (-not (Get-Command mvn -ErrorAction SilentlyContinue)) { . "$env:USERPROFILE\tools\env.ps1" }
Push-Location pipeline-script-sync
mvn -B test
$testExit = $LASTEXITCODE
Pop-Location
if ($testExit -ne 0) { throw "mvn test failed with exit code $testExit" }
```

Expected: `BUILD SUCCESS`; the Surefire summary includes the existing `SyncServiceIntegrationTest`, `DiffServiceTest` and the new `DeviceEnrollmentTest`, `DeviceAuthApiTest`, `SyncDashboardSetupUiTest` classes with zero failures and zero errors.

- [ ] **Step 2: Build the 2.0.0 HPI without re-running tests**

Run at the repository root:

```powershell
.\build.ps1 -SkipTests
```

Expected: the build log starts with `Building pipeline-script-sync 2.0.0 with Maven...` and, after the Maven output, ends with these three lines (the absolute path prefix before `\pipeline-script-sync\target\...` and `\dist\...` matches your checkout directory):

```text
Build succeeded: <repo>\pipeline-script-sync\target\pipeline-script-sync-2.0.0.hpi
Copied to:       <repo>\dist\pipeline-script-sync-2.0.0.hpi
Version:         2.0.0
```

- [ ] **Step 3: Verify both artifacts and unchanged `build.ps1`/`build.bat`**

Run:

```powershell
Test-Path -LiteralPath 'pipeline-script-sync\target\pipeline-script-sync-2.0.0.hpi'
Test-Path -LiteralPath 'dist\pipeline-script-sync-2.0.0.hpi'
Test-Path -LiteralPath 'dist\pipeline-script-sync-1.0.0.hpi'
git diff --exit-code -- dist/pipeline-script-sync-1.0.0.hpi
git diff --exit-code -- build.ps1 build.bat
(Get-Item -LiteralPath 'dist\pipeline-script-sync-1.0.0.hpi').Length
(Get-Item -LiteralPath 'dist\pipeline-script-sync-2.0.0.hpi').Length
```

Expected: the first three commands print `True`; both `git diff` commands print nothing and exit `0`; the last line for `1.0.0` is `120864` and the `2.0.0` file is a positive size different from `120864`.

- [ ] **Step 4: Commit the generated 2.0.0 artifact**

```powershell
git add dist/pipeline-script-sync-2.0.0.hpi
git commit -m "build: add pipeline-script-sync-2.0.0.hpi release artifact"
```

---

### Task 25: Update `README.md` install links and device-enrollment setup

**Files:**
- Modify: `README.md`

- [ ] **Step 1: Update artifact links, repository layout, and install references to 2.0.0**

In `README.md`, replace:

```markdown
A prebuilt, versioned plugin is included at [`dist/pipeline-script-sync-1.0.0.hpi`](dist/pipeline-script-sync-1.0.0.hpi) — install it directly without building. See [`CHANGELOG.md`](CHANGELOG.md) for release notes.
```

with:

```markdown
A prebuilt, versioned plugin is included at [`dist/pipeline-script-sync-2.0.0.hpi`](dist/pipeline-script-sync-2.0.0.hpi) — install it directly without building. The previous [`dist/pipeline-script-sync-1.0.0.hpi`](dist/pipeline-script-sync-1.0.0.hpi) remains in the repository for legacy installations. See [`CHANGELOG.md`](CHANGELOG.md) for release notes.
```

Then replace:

```text
pipeline-script-sync/            # Jenkins plugin source (Java 17, Jenkins >= 2.479.3)
dist/
  pipeline-script-sync-1.0.0.hpi # Prebuilt installable plugin artifact (versioned)
watcher/
  watcher.ps1                    # Local file watcher (PowerShell 5.1+)
  config.sample.json             # Sample watcher configuration
build.ps1 / build.bat            # Build scripts for the plugin
docs/USAGE.md                    # Vietnamese usage guide
CHANGELOG.md                     # Release history
LICENSE                          # MIT license
README.md                        # This guide (English)
```

with:

```text
pipeline-script-sync/            # Jenkins plugin source (Java 17, Jenkins >= 2.479.3)
dist/
  pipeline-script-sync-2.0.0.hpi # Prebuilt 2.0.0 plugin artifact (current)
  pipeline-script-sync-1.0.0.hpi # Prebuilt 1.0.0 plugin artifact (legacy installations)
watcher/
  setup.ps1                      # Device enrollment wizard (PowerShell 5.1+)
  watcher.ps1                    # Local file watcher (PowerShell 5.1+)
  config.sample.json             # Sample 2.0.0 device-token watcher configuration
build.ps1 / build.bat            # Build scripts for the plugin
docs/USAGE.md                    # Vietnamese usage guide
CHANGELOG.md                     # Release history
LICENSE                          # MIT license
README.md                        # This guide (English)
```

Then replace:

```markdown
1. Download [`dist/pipeline-script-sync-1.0.0.hpi`](dist/pipeline-script-sync-1.0.0.hpi).
2. In Jenkins: **Manage Jenkins → Plugins → Advanced settings → Deploy Plugin** (or **Upload Plugin**), choose `pipeline-script-sync-1.0.0.hpi`, and restart Jenkins if asked.
```

with:

```markdown
1. Download [`dist/pipeline-script-sync-2.0.0.hpi`](dist/pipeline-script-sync-2.0.0.hpi).
2. In Jenkins: **Manage Jenkins → Plugins → Advanced settings → Deploy Plugin** (or **Upload Plugin**), choose `pipeline-script-sync-2.0.0.hpi`, and restart Jenkins if asked.
3. Legacy installations can still install `dist/pipeline-script-sync-1.0.0.hpi`; 2.0.0 keeps admin Basic auth and existing endpoint contracts compatible.
```

Then replace:

```markdown
- `pipeline-script-sync/target/pipeline-script-sync-1.0.0.hpi` — upload this to Jenkins
- `dist/pipeline-script-sync-1.0.0.hpi` — copied automatically by `build.ps1` / `build.bat`
```

with:

```markdown
- `pipeline-script-sync/target/pipeline-script-sync-2.0.0.hpi` — upload this to Jenkins
- `dist/pipeline-script-sync-2.0.0.hpi` — copied automatically by `build.ps1` / `build.bat`
- `dist/pipeline-script-sync-1.0.0.hpi` is kept unchanged; the build never deletes older artifacts in `dist/`.
```

- [ ] **Step 2: Replace the API-token setup section with device enrollment**

Replace the entire section from `## 2. Set up an API token and configure the watcher` up to (but not including) `## 3. Review workflow on Jenkins` with:

````markdown
## 2. Enroll a device and configure the watcher

Device tokens are the recommended setup. A token lets the watcher read pipeline scripts and report pending changes, but not push, dismiss, revoke, or manage enrollment. Admin actions stay in Jenkins.

### 2.1 Generate a one-time enrollment code

1. Sign in to Jenkins as an administrator.
2. Open **Manage Jenkins → Script Sync**.
3. In the **Device enrollment** section, click **Generate enrollment code**.
4. Copy the code from the one-time page. It is 32 Crockford Base32 characters shown in eight groups of four, expires after **15 minutes**, can be used once, and generating a new code invalidates the previous code. Jenkins never stores the raw code, only its SHA-256 hash.

### 2.2 Run the setup wizard

On the Windows workstation, from the repository root:

```powershell
powershell -ExecutionPolicy Bypass -File .\watcher\setup.ps1 -JenkinsUrl "http://localhost:8080/jenkins"
```

The wizard prompts for:

- the watch folder (must already exist and contain your `.groovy` files),
- the device name (default `%COMPUTERNAME`),
- the enrollment code (typed interactively; never passed on the command line or saved to disk).

Optional parameters: `-WatchFolder`, `-DeviceName`, `-Config` (defaults to `config.json` next to `setup.ps1`), and `-Force` (replace an existing config without the confirmation prompt; a backup is still written).

The wizard validates the inputs, posts `{code, deviceName}` to `/script-sync-api/enroll`, tests the new token against `GET /script-sync-api/jobs`, backs up any existing config/token as `<name>.bak-yyyyMMdd-HHmmss`, encrypts the token with Windows DPAPI (current user, current machine), writes `<config>.token`, and writes a new-style config:

```json
{
  "JenkinsUrl": "http://localhost:8080/jenkins",
  "WatchFolder": "C:\\work\\pipeline-scripts",
  "TokenFile": "C:\\work\\watcher\\config.json.token",
  "JobMap": {
    "team/app/deploy.groovy": "team/app/deploy",
    "deploy.groovy": "folder/deploy-job"
  },
  "DebounceMs": 2000,
  "RescanSec": 30
}
```

If a config already exists, the wizard asks `The config file exists. Replace it? A backup will be saved beside it [y/N]` before enrolling; answering anything other than `y` or `yes` exits without creating a device. Existing `JobMap`, `DebounceMs`, and `RescanSec` values are copied; legacy `UserId` and `ApiTokenEnv` fields are not. A non-local plain-HTTP URL prints a warning because the token travels in a header. Use HTTPS in production.

### 2.3 Config fields

| Field | Required | Description |
|---|---|---|
| `JenkinsUrl` | Yes | Jenkins base URL **including context path** if Jenkins is deployed under one (for example `http://localhost:8080/jenkins`). |
| `WatchFolder` | Yes | Folder containing `.groovy` pipeline scripts. Subfolders are watched recursively. Must exist at startup. |
| `TokenFile` | Yes (device style) | DPAPI-protected token file created by `setup.ps1`. A relative path is resolved next to the config file. |
| `JobMap` | No | Optional map from relative path to Jenkins job full name. Keys accept `\` or `/`, are matched case-insensitively, and may include or omit `.groovy`. |
| `DebounceMs` | No | Wait time after an edit before syncing, in milliseconds (default `2000`). |
| `RescanSec` | No | Periodic two-way rescan interval in seconds (default `30`). The watcher backs off up to 300 seconds when Jenkins API calls fail. |
| `UserId` | Legacy | Jenkins user id used with `ApiTokenEnv` when `TokenFile` is absent. |
| `ApiTokenEnv` | Legacy | Name of the environment variable holding a Jenkins API token (default `JENKINS_API_TOKEN`). |

### 2.4 Token file and DPAPI notes

- The token file contains DPAPI-encrypted ciphertext, not `pss_...` plaintext. It is bound to the current Windows user on this machine and is **not portable**. Copying it to another user or machine produces a clear `cannot be decrypted` error; run `setup.ps1` again on that machine.
- Keep the token file out of shared and cloud-synced folders. Do not copy or commit it (`.gitignore` covers `*.token` and `.bak-*` files).
- Optional hardening: restrict NTFS access with `icacls` (adjust the path to your config folder):

  ```powershell
  icacls "$env:USERPROFILE\pipeline-sync\config.json.token" /inheritance:r /grant:r "$($env:USERNAME):(R,W)"
  ```

- If a device is lost or a workstation is rebuilt, open **Manage Jenkins → Script Sync** and click **Revoke** next to the device; its token stops working on the next request. The row becomes `REVOKED` (retained for audit and purged only when the 100-device limit is reached). Re-enroll the workstation with a new code.

### 2.5 Start the watcher

```powershell
powershell -ExecutionPolicy Bypass -File .\watcher\watcher.ps1 -Config .\watcher\config.json
```

The watcher prints its auth mode (`device token` or `legacy Basic`), watch folder, state file, and token file path (never the token). Its state is stored next to the config as `<config>.state.json`.

### 2.6 Recursive watching and mapping

The watcher walks `WatchFolder` recursively (skipping directory junctions and symbolic links, logged once per session), and `FileSystemWatcher` watches subdirectories too. A file's job name is its relative path with `/` separators and without `.groovy`:

- `deploy.groovy` → `deploy`
- `team/app/deploy.groovy` → `team/app/deploy`

`JobMap` overrides the derived name. Lookup is case-insensitive:

1. Relative path with extension, for example `team/app/deploy.groovy`.
2. Relative path without extension, for example `team/app/deploy`.
3. For files directly in `WatchFolder` only, the legacy flat key (`deploy.groovy` or `deploy`).
4. Otherwise the derived relative path without extension.

A flat legacy key is never applied to a nested file. A one-time `[map]` line is printed per file per session when the resolved job differs from the file base name.

### 2.7 First run and `-InitialPull`

The watcher never calls `POST /script-sync-api/push`, never creates a Jenkins job, and never overwrites either side on first contact. For a local file with no saved state:

| Situation | Watcher action |
|---|---|
| Mapped job does not exist (`404`) | `[skip] job '...' does not exist on Jenkins; not creating it.`; state stays empty and rescans re-check. |
| Job is not inline | `[skip] job '...' is not inline`; state stays empty and rescans re-check. |
| Job exists, same script hash | `[seed] '...' already matches job '...'; no action.` and the hash is saved. |
| Job exists, different script hash | `[report] initial difference ...`; a pending change is reported for review and neither file changes. |
| Job exists, `-InitialPull` is set, file was present at startup | `[pull] initial sync ...`; the remote script overwrites the local file while preserving its UTF-8 BOM, and the hash is saved. |
| Job exists, `-InitialPull` is set, file was created after startup | Normal first-contact rules above; the new file is never overwritten. |

After first contact, the two-way state machine applies:

| Local file | Jenkins script | Watcher action |
|---|---|---|
| Changed | Unchanged | `[report]` — registers a pending change for review on Jenkins |
| Unchanged | Changed | `[pull]` — updates the local file from Jenkins |
| Changed | Changed | `[conflict]` — opens `code --diff` in VS Code for manual resolution (once per revision pair) |
| Same | Same | Nothing to do |

Additional watcher behavior:

- After reporting a local edit, the watcher waits for Jenkins review and **never pulls over the local edit** while the proposed change is pending.
- If a pending change is dismissed on Jenkins, the watcher keeps the local file and stops reporting that same local revision until you edit it again.
- Empty `.groovy` files are skipped with `[skip]`; non-inline jobs are skipped with the explicit skip line above. Skip lines are de-duplicated per file and reason per session.
- `Deleted` and `Renamed` events are reconciled; state keys remain absolute paths, so 1.0.0 state for root-level files is reused. Conflict temp files are created under `%TEMP%\pipeline-script-sync`, cleaned on exit, and old files are purged after a day.
- If `FileSystemWatcher` reports a buffer overflow, the watcher logs `[warn] watcher buffer overflow; scheduling a full rescan` and performs a full recursive rescan on the next loop iteration.
- If a device token is revoked or invalid, the watcher logs a one-time `[auth] device token rejected ...` hint, keeps running with backoff, and uses a new token only after you re-run `setup.ps1` and restart the watcher.

The watcher requires Windows PowerShell 5.1+.

### 2.8 Legacy setup (Jenkins user + API token)

Existing 1.0.0 configurations with `UserId` and `ApiTokenEnv` keep working; no device token is required. The Jenkins user must have **ADMINISTER** permission.

1. Create an API token in Jenkins: avatar → **Security** → **Add new token** → name it `script-sync`.
2. Store it in an environment variable and open a new terminal:

   ```powershell
   [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', '<TOKEN>', 'User')
   ```
3. Use a config without `TokenFile`:

   ```json
   {
     "JenkinsUrl": "http://localhost:8080/jenkins",
     "UserId": "admin",
     "ApiTokenEnv": "JENKINS_API_TOKEN",
     "WatchFolder": "C:\\work\\pipeline-scripts",
     "JobMap": {
       "deploy.groovy": "folder/deploy-job"
     },
     "DebounceMs": 2000,
     "RescanSec": 30
   }
   ```

   If both `TokenFile` and `UserId` are present, device authentication is used and the watcher warns that the legacy fields are ignored. Legacy configs still get the recursive watcher, relative-path mapping, and safe first run without pushing.

The watcher warns if a non-local URL uses plain HTTP because the API token travels in the `Authorization` header. To move a legacy setup to a device token, run `setup.ps1`, then revoke the old device (if any) or delete the old API token in Jenkins.
````

- [ ] **Step 3: Verify the section headings and links**

Run:

```powershell
Select-String -Path 'README.md' -Pattern '^## |^### |pipeline-script-sync-2\.0\.0\.hpi|setup\.ps1' | ForEach-Object { $_.Line }
```

Expected to include `## 2. Enroll a device and configure the watcher`, subsections `2.1` through `2.8`, `## 3. Review workflow on Jenkins`, and links to `dist/pipeline-script-sync-2.0.0.hpi` and `setup.ps1`.

- [ ] **Step 4: Commit**

```powershell
git add README.md
git commit -m "docs: document device enrollment and recursive watcher setup in README"
```

---

### Task 26: Update `README.md` API reference, troubleshooting, and code overview

**Files:**
- Modify: `README.md`

- [ ] **Step 1: Replace the REST API section**

Replace the section from `## 4. REST API` up to (but not including) `## 5. VS Code experience` with:

````markdown
## 4. REST API

Base path: `/script-sync-api`

Two credential types are accepted:

- **Admin:** Jenkins session or HTTP Basic auth with a Jenkins user and API token. Admin requests keep every 1.0.0 behavior and can reach every endpoint.
- **Device token:** `X-Script-Sync-Token: pss_...` header returned once by `/script-sync-api/enroll`. Device tokens can only call `GET /jobs`, `GET /status`, `GET /pull`, and `POST /report`; `push`, `dismiss`, and `revoke` return `403 FORBIDDEN`.

`POST /script-sync-api/enroll` is unauthenticated by design; the one-time enrollment code is the credential. No other endpoint accepts anonymous access; requests with neither an admin session/Basic auth nor a valid device header keep Jenkins's `403` response. Admin authentication wins when both are present.

| Endpoint | Method | Auth | Body / Query | Response |
|---|---|---|---|---|
| `/script-sync-api/jobs` | GET | Admin or device | – | List of pipeline jobs with `scriptHash`, `definitionType`, `actionableChanges`, and actionable `pendingChanges` count |
| `/script-sync-api/status?job=X` | GET | Admin or device | `job` | Hash, `definitionType`, actionable change count, and `actionableChanges` for one job |
| `/script-sync-api/pull?job=X` | GET | Admin or device | `job` | Current inline script of the job (`script`, `scriptHash`, `sandbox`, ...) |
| `/script-sync-api/report` | POST | Admin or device | JSON `{jobFullName, script, localPath?, note?}` | `REPORTED` or `UNCHANGED` + unified diff; device reports set `reportedBy` to `device:<name>` |
| `/script-sync-api/enroll` | POST | One-time code | JSON `{code, deviceName}` | `200 ENROLLED` with `deviceId`, `deviceName`, `token`, `createdAt`; the token is shown once |
| `/script-sync-api/revoke` | POST | Admin only | JSON `{deviceId}` | `REVOKED` with `alreadyRevoked`, or `404 DEVICE_NOT_FOUND` |
| `/script-sync-api/push` | POST | Admin only | JSON `{id}` or `{jobFullName, script}` | `APPLIED`, `STALE`, `UNCHANGED`, or an error status; device tokens get `403 FORBIDDEN` |
| `/script-sync-api/dismiss` | POST | Admin only | JSON `{id}` | `DISMISSED`; device tokens get `403 FORBIDDEN` |

Notes:

- Mutating API endpoints accept only **POST** with `Content-Type: application/json`; other content types return `415` and GET requests are rejected. Bodies are limited to 2 MB (`413 TOO_LARGE`); scripts are limited to 1 MB and must not be blank.
- Response status codes: `400 BAD_REQUEST`, `401 UNAUTHORIZED` (bad/revoked device token) or `INVALID_CODE`, `403 FORBIDDEN`, `404 JOB_NOT_FOUND` / `NOT_FOUND` / `DEVICE_NOT_FOUND`, `409` for `NOT_ACTIONABLE` / `UNSUPPORTED` / `LIMIT_REACHED` / `DEVICE_LIMIT_REACHED`, `413 TOO_LARGE`, and `429 TOO_MANY_ATTEMPTS` for enrollment throttling (with `Retry-After`). Enrollment and revoke persistence failures return `500 ERROR`; existing endpoints keep their 1.0.0 `ERROR` mapping (`400`).
- Enrollment codes are normalized by trimming, removing dashes/whitespace, and uppercasing; they must be 32 Crockford Base32 characters (`^[0-9A-HJKMNP-TV-Z]{32}$`), expire after 15 minutes, and are single-use. Ten failed enrollment attempts within 60 seconds trigger `429` with `Retry-After`.
- Only SHA-256 hashes of device tokens and enrollment codes are stored in Jenkins. Device tokens start with `pss_` (47 characters, 256 bits) and are returned only by `/enroll` with `Cache-Control: no-store`.
- `scriptHash` is SHA-256 lowercase hex over UTF-8 bytes, matching the PowerShell watcher for non-ASCII text and CRLF/LF content. `localPath` and `note` are truncated to configured metadata limits.
- The API is exempt from Jenkins browser CSRF crumbs because it authenticates every request itself and mutating endpoints accept JSON only. Dashboard forms (`generateCode`, `revoke-<id>`, `prune`, `push`, `dismiss`) keep CSRF crumbs.
- Do not send tokens or API tokens over plain HTTP to non-local Jenkins.

Examples:

```powershell
# Admin API token
$headers = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('admin:API_TOKEN')) }
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/jobs' -Headers $headers

# Device token (returned once by setup.ps1 / enroll)
$tokenHeaders = @{ 'X-Script-Sync-Token' = '<pss_...>' }
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/jobs' -Headers $tokenHeaders
```
````

- [ ] **Step 2: Replace the troubleshooting table**

Replace the table under `## 6. Troubleshooting` (from the header row through the Maven out-of-memory row) with:

```markdown
| Symptom | Cause / Fix |
|---|---|
| `401 UNAUTHORIZED` / `[auth] device token rejected` | The device token was revoked or is invalid. Generate a new code in **Manage Jenkins → Script Sync**, run `setup.ps1` again, and restart the watcher. |
| `403 Forbidden` from watcher | With legacy Basic auth: wrong/expired API token or the user lacks `ADMINISTER`. With a device token: a reverse proxy may be stripping the `X-Script-Sync-Token` header (check proxy header forwarding) or Jenkins returned its access-denied page. |
| `setup.ps1` says the token file cannot be decrypted | The DPAPI token file was copied from another Windows user or machine. Run `setup.ps1` again on this machine with a new enrollment code. |
| `setup.ps1` reports `INVALID_CODE` | The code is expired (15 minutes), already used, or replaced by a newer code. Generate a new code and retry. |
| `setup.ps1` reports `DEVICE_LIMIT_REACHED` | 100 devices are enrolled and none are revoked. Revoke an unused device in the dashboard and generate a new code. |
| `setup.ps1` reports the Script Sync API was not found | `JenkinsUrl` is missing the context path (for example `/jenkins`) or plugin 2.0.0 is not installed. |
| Watcher skips a job (`[skip] ... is not inline`) | The job uses "Pipeline script from SCM"; the plugin supports inline Pipeline scripts only. |
| Watcher logs `[skip] job '...' does not exist on Jenkins; not creating it.` | The mapped job does not exist. Create the job in Jenkins or fix `JobMap`; the watcher never creates jobs. |
| Watcher returns 404 | `JenkinsUrl` is missing the context path (for example `/jenkins`) or the job name in `JobMap` is wrong. Nested files derive `folder/sub/job` from the relative path. |
| Banner does not appear | No changes in `PENDING`/`STALE` state, the current user is not an admin, or the change was already applied/dismissed; check the watcher console output. |
| Watcher does not see changes | Files must be under `WatchFolder` with the `.groovy` extension. Directory junctions/symlinks are skipped (one warning per session). Delete/rename events also trigger reconciliation. |
| Watcher repeats old local edits after dismiss | This is intentional: a dismissed local revision is kept locally and not re-reported until the file changes again. |
| Watcher cannot find config / token | Ensure `watcher\config.json` and the `TokenFile` it names exist; for legacy configs ensure the environment variable named by `ApiTokenEnv` is set in the current terminal. |
| First run reports a difference instead of pushing | Expected in 2.0.0: the watcher never pushes on first contact. Review the pending change in **Manage Jenkins → Script Sync**, or use `-InitialPull` for startup files if Jenkins is authoritative. |
| `java` or `mvn` not found when building | Install JDK 17+ and Maven 3.9+, or set `JAVA_HOME` / `MAVEN_HOME`; `build.ps1` also tries `%USERPROFILE%\tools\env.ps1` if present. |
| Maven runs out of memory | Use a larger page file, run `mvn -DforkCount=0` for tests, or add `-XX:+UseSerialGC` to `MAVEN_OPTS`. |
```

- [ ] **Step 3: Replace the code overview list**

Replace the bullet list under `## 7. Code overview` with:

```markdown
- `PluginImpl` — persists pending changes, enrolled devices, and the active enrollment code to `$JENKINS_HOME/plugins/pipeline-script-sync.xml` (XStream); batched saves and bounded storage.
- `PendingChange` / `ChangeStatus` — model and lifecycle `PENDING → APPLIED | DISMISSED | STALE`.
- `SyncDevice` / `EnrollmentCode` — persisted device metadata (token hash, revocation) and one-time code metadata (code hash, expiry, consumption); no raw secrets.
- `SyncActor` — admin or device principal passed to `SyncService`.
- `SyncAuthService` — enrollment code generation, hashing, enrollment, device authentication, revocation, failure throttling, and cleanup.
- `ScriptSyncCrumbExclusion` — exempts `/script-sync-api/*` from browser CSRF crumbs.
- `DiffService` — unified and side-by-side diffs (`java-diff-utils`); raw text segments escaped once by Jelly.
- `SyncService` — business logic: actor-aware report, push/pushScript/dismiss, serialized mutations, validation, audit logs, SHA-256 conflict hashes.
- `ScriptSyncApi` — REST `UnprotectedRootAction` mounted at `/script-sync-api/*`; admin or device auth, endpoint capabilities, POST-only mutations and JSON/size validation, `enroll`, and `revoke`.
- `SyncDashboard` — `ManagementLink` page at `/manage/script-sync/` with device enrollment, one-time code page, device table/revoke, filters, prune, detail diff, and push/dismiss actions.
- `SyncBannerDecorator` — admin-only `PageDecorator` that renders the pending-changes banner on every page.
- `SyncActionFactory` + `SyncBadgeAction` — per-job **Script Sync (n)** link counting actionable changes only.
- `watcher/setup.ps1` — interactive Windows enrollment wizard (DPAPI token, config backup, connection test).
- `watcher/watcher.ps1` — `FileSystemWatcher` + persisted two-way sync state machine (report/pull/conflict/dismiss) with device-token or legacy Basic auth, recursive mapping, and safe first run.
- `build.ps1` / `build.bat` — one-command build producing versioned `.hpi` files in `target/` and `dist/`.
```

- [ ] **Step 4: Commit**

```powershell
git add README.md
git commit -m "docs: document API auth matrix, device troubleshooting, and new code overview in README"
```

---

### Task 27: Mirror the 2.0.0 documentation in `docs/USAGE.md`

**Files:**
- Modify: `docs/USAGE.md`

- [ ] **Step 1: Update artifact links, repository layout, install and build outputs**

In `docs/USAGE.md`, replace:

```markdown
Artifact plugin đã build sẵn, có version: [`dist/pipeline-script-sync-1.0.0.hpi`](../dist/pipeline-script-sync-1.0.0.hpi). Xem lịch sử thay đổi tại [`CHANGELOG.md`](../CHANGELOG.md).
```

with:

```markdown
Artifact plugin đã build sẵn, có version: [`dist/pipeline-script-sync-2.0.0.hpi`](../dist/pipeline-script-sync-2.0.0.hpi). Bản [`dist/pipeline-script-sync-1.0.0.hpi`](../dist/pipeline-script-sync-1.0.0.hpi) vẫn được giữ cho cài đặt cũ. Xem lịch sử thay đổi tại [`CHANGELOG.md`](../CHANGELOG.md).
```

Then replace:

```text
pipeline-script-sync/                # Jenkins plugin (Java 17, Jenkins >= 2.479.3)
  target/pipeline-script-sync-1.0.0.hpi  # artifact sau khi build
dist/
  pipeline-script-sync-1.0.0.hpi     # artifact cài lên Jenkins (versioned)
watcher/
  watcher.ps1                        # watcher phía máy dev (PowerShell 5.1+)
  config.sample.json                 # cấu hình mẫu
docs/USAGE.md                        # tài liệu này
CHANGELOG.md                         # lịch sử version
LICENSE                              # MIT License
```

with:

```text
pipeline-script-sync/                # Jenkins plugin (Java 17, Jenkins >= 2.479.3)
  target/pipeline-script-sync-2.0.0.hpi  # artifact sau khi build
dist/
  pipeline-script-sync-2.0.0.hpi     # artifact 2.0.0 cài lên Jenkins (hiện tại)
  pipeline-script-sync-1.0.0.hpi     # artifact 1.0.0 (cho cài đặt cũ)
watcher/
  setup.ps1                          # wizard đăng ký thiết bị (PowerShell 5.1+)
  watcher.ps1                        # watcher phía máy dev (PowerShell 5.1+)
  config.sample.json                 # cấu hình mẫu kiểu device token
docs/USAGE.md                        # tài liệu này
CHANGELOG.md                         # lịch sử version
LICENSE                              # MIT License
```

Then replace:

```markdown
2. **Cài lên Jenkins thật:** Manage Jenkins → Plugins → Advanced → Upload Plugin → chọn `dist/pipeline-script-sync-1.0.0.hpi` (hoặc file versioned trong `pipeline-script-sync/target/` sau khi build).
```

with:

```markdown
2. **Cài lên Jenkins thật:** Manage Jenkins → Plugins → Advanced → Upload Plugin → chọn `dist/pipeline-script-sync-2.0.0.hpi` (hoặc file versioned trong `pipeline-script-sync/target/` sau khi build). Bản `dist/pipeline-script-sync-1.0.0.hpi` vẫn có thể cài cho hệ thống cũ; 2.0.0 giữ tương thích Basic auth admin và contract endpoint hiện có.
```

Then replace:

```markdown
Kết quả có version:

- `pipeline-script-sync/target/pipeline-script-sync-1.0.0.hpi`
- `dist/pipeline-script-sync-1.0.0.hpi` (do `build.ps1` copy)
```

with:

```markdown
Kết quả có version:

- `pipeline-script-sync/target/pipeline-script-sync-2.0.0.hpi`
- `dist/pipeline-script-sync-2.0.0.hpi` (do `build.ps1` copy)
- `dist/pipeline-script-sync-1.0.0.hpi` được giữ nguyên; build không xoá artifact cũ trong `dist/`.
```

- [ ] **Step 2: Replace section 3 with device enrollment and recursive watcher docs**

Replace the section from `## 3. Tạo API token và cấu hình watcher` up to (but not including) `## 4. Quy trình review trên Jenkins` with:

````markdown
## 3. Đăng ký thiết bị và cấu hình watcher

Device token là cách cấu hình khuyến nghị. Token cho phép watcher đọc script Pipeline và report thay đổi đang chờ review, nhưng **không** thể push, dismiss, revoke hay quản lý enrollment. Các thao tác admin vẫn thực hiện trên Jenkins.

### 3.1 Tạo mã enrollment một lần

1. Đăng nhập Jenkins bằng tài khoản admin.
2. Mở **Manage Jenkins → Script Sync**.
3. Trong mục **Device enrollment**, bấm **Generate enrollment code**.
4. Copy mã trên trang hiển thị một lần. Mã gồm 32 ký tự Crockford Base32, hiển thị thành 8 nhóm 4 ký tự, hết hạn sau **15 phút**, chỉ dùng được một lần; tạo mã mới sẽ vô hiệu hoá mã cũ. Jenkins không lưu mã thô, chỉ lưu hash SHA-256.

### 3.2 Chạy wizard setup

Trên máy Windows, tại thư mục gốc của repo:

```powershell
powershell -ExecutionPolicy Bypass -File .\watcher\setup.ps1 -JenkinsUrl "http://localhost:8080/jenkins"
```

Wizard sẽ hỏi:

- thư mục watch (phải tồn tại, chứa các file `.groovy`),
- tên thiết bị (mặc định `%COMPUTERNAME`),
- mã enrollment (nhập trực tiếp, không truyền qua command line và không ghi ra đĩa).

Tham số tuỳ chọn: `-WatchFolder`, `-DeviceName`, `-Config` (mặc định `config.json` cạnh `setup.ps1`), `-Force` (thay config hiện có không cần xác nhận; vẫn tạo backup).

Wizard kiểm tra dữ liệu, gửi `{code, deviceName}` tới `/script-sync-api/enroll`, thử token mới bằng `GET /script-sync-api/jobs`, backup config/token cũ thành `<tên>.bak-yyyyMMdd-HHmmss`, mã hoá token bằng Windows DPAPI (user hiện tại, máy hiện tại), ghi `<config>.token`, và ghi config kiểu mới:

```json
{
  "JenkinsUrl": "http://localhost:8080/jenkins",
  "WatchFolder": "C:\\work\\pipeline-scripts",
  "TokenFile": "C:\\work\\watcher\\config.json.token",
  "JobMap": {
    "team/app/deploy.groovy": "team/app/deploy",
    "deploy.groovy": "folder/deploy-job"
  },
  "DebounceMs": 2000,
  "RescanSec": 30
}
```

Nếu config đã tồn tại, wizard hỏi `The config file exists. Replace it? A backup will be saved beside it [y/N]` trước khi enroll; trả lời khác `y`/`yes` sẽ thoát mà không tạo device. `JobMap`, `DebounceMs`, `RescanSec` cũ được giữ lại; `UserId`/`ApiTokenEnv` legacy không được copy.

URL `http://` tới máy không phải localhost sẽ in cảnh báo vì token đi trong header không mã hoá. Production nên dùng HTTPS.

### 3.3 Các field config

| Field | Bắt buộc | Mô tả |
|---|---|---|
| `JenkinsUrl` | Có | URL gốc Jenkins, **bao gồm context path** nếu có (ví dụ `http://localhost:8080/jenkins`). |
| `WatchFolder` | Có | Thư mục chứa script `.groovy`; watcher theo dõi đệ quy cả thư mục con. Phải tồn tại khi khởi động. |
| `TokenFile` | Có (kiểu device) | File token được DPAPI bảo vệ, do `setup.ps1` tạo. Đường dẫn tương đối tính từ thư mục file config. |
| `JobMap` | Không | Map đường dẫn tương đối → tên job đầy đủ. Key nhận `\` hoặc `/`, không phân biệt hoa thường, có hoặc không có `.groovy`. |
| `DebounceMs` | Không | Thời gian chờ sau sửa file, mili giây (mặc định `2000`). |
| `RescanSec` | Không | Chu kỳ quét hai chiều định kỳ, giây (mặc định `30`). Backoff tối đa 300 giây khi API lỗi. |
| `UserId` | Legacy | User id Jenkins dùng cùng `ApiTokenEnv` khi không có `TokenFile`. |
| `ApiTokenEnv` | Legacy | Tên biến môi trường chứa API token Jenkins (mặc định `JENKINS_API_TOKEN`). |

### 3.4 Token file và DPAPI

- Token file chứa ciphertext DPAPI, không phải chuỗi `pss_...`. File gắn với user Windows và máy hiện tại, **không portable**. Copy sang user/máy khác sẽ lỗi rõ ràng `cannot be decrypted`; hãy chạy lại `setup.ps1` trên máy đó.
- Không để token file trong thư mục chia sẻ/cloud sync. Không copy hay commit (`.gitignore` đã bỏ qua `*.token` và file `.bak-*`).
- Tuỳ chọn siết quyền NTFS bằng `icacls` (chỉnh đường dẫn theo thực tế):

  ```powershell
  icacls "$env:USERPROFILE\pipeline-sync\config.json.token" /inheritance:r /grant:r "$($env:USERNAME):(R,W)"
  ```

- Nếu mất thiết bị hoặc cài lại máy, mở **Manage Jenkins → Script Sync** và bấm **Revoke** cạnh device đó; token ngừng hoạt động ngay từ request kế tiếp. Device cũ chuyển sang `REVOKED` (giữ lại để audit, chỉ bị xoá khi danh sách đạt giới hạn 100 thiết bị). Sau đó chạy lại `setup.ps1` với mã mới.

### 3.5 Chạy watcher

```powershell
powershell -ExecutionPolicy Bypass -File .\watcher\watcher.ps1 -Config .\watcher\config.json
```

Watcher in chế độ xác thực (`device token` hoặc `legacy Basic`), thư mục watch, file state và đường dẫn token file (không bao giờ in token). State lưu cạnh config tại `<config>.state.json`.

### 3.6 Theo dõi đệ quy và mapping

Watcher duyệt `WatchFolder` đệ quy (bỏ qua junction/symbolic link, cảnh báo một lần mỗi session) và `FileSystemWatcher` cũng theo dõi thư mục con. Tên job là đường dẫn tương đối dùng `/`, bỏ `.groovy`:

- `deploy.groovy` → `deploy`
- `team/app/deploy.groovy` → `team/app/deploy`

`JobMap` ghi đè tên suy ra. Thứ tự tra cứu (không phân biệt hoa thường):

1. Đường dẫn tương đối có đuôi, ví dụ `team/app/deploy.groovy`.
2. Đường dẫn tương đối không đuôi, ví dụ `team/app/deploy`.
3. Chỉ với file nằm trực tiếp trong `WatchFolder`: key phẳng legacy (`deploy.groovy` hoặc `deploy`).
4. Còn lại dùng đường dẫn tương đối không đuôi.

Key phẳng không bao giờ áp cho file lồng trong thư mục con. Watcher in `[map]` một lần cho mỗi file mỗi session khi tên job khác tên file.

### 3.7 Lần chạy đầu và `-InitialPull`

Watcher **không bao giờ** gọi `POST /script-sync-api/push`, không tạo job Jenkins, và không ghi đè bên nào ở lần tiếp xúc đầu. Với file local chưa có state:

| Tình huống | Watcher làm gì |
|---|---|
| Job không tồn tại (`404`) | `[skip] job '...' does not exist on Jenkins; not creating it.`; state để trống, rescan kiểm tra lại. |
| Job không dùng inline script | `[skip] job '...' is not inline`; state để trống, rescan kiểm tra lại. |
| Job tồn tại, hash giống local | `[seed] '...' already matches job '...'; no action.` và lưu hash. |
| Job tồn tại, hash khác local | `[report] initial difference ...`; tạo pending change để review, không bên nào bị sửa. |
| Có `-InitialPull`, file đã tồn tại lúc khởi động | `[pull] initial sync ...`; script từ Jenkins ghi vào file local (giữ nguyên trạng thái BOM UTF-8) và lưu hash. |
| Có `-InitialPull`, file được tạo sau khi watcher chạy | Áp dụng quy tắc tiếp xúc đầu bình thường; file mới không bị ghi đè. |

Sau lần tiếp xúc đầu, máy trạng thái hai chiều giữ nguyên:

| File local | Script trên Jenkins | Hành động của watcher |
|---|---|---|
| Đổi | Không đổi | `[report]` — đăng ký pending change để review trên Jenkins |
| Không đổi | Đổi | `[pull]` — cập nhật file local từ Jenkins |
| Đổi | Đổi | `[conflict]` — mở `code --diff` trong VS Code để xử lý thủ công (một lần mỗi cặp revision) |
| Giống nhau | Giống nhau | Không làm gì |

Hành vi bổ sung:

- Sau khi report, watcher giữ file local và **không pull đè** trong lúc chờ review.
- Nếu pending change bị **Dismiss**, watcher giữ file local và không report lại đúng revision đó cho tới khi file đổi.
- File `.groovy` rỗng bị bỏ qua với `[skip]`; job non-inline bị bỏ qua với log trên. Log skip được gom một lần cho mỗi file/lý do mỗi session.
- Sự kiện `Deleted`/`Renamed` được đối soát; state key vẫn là đường dẫn tuyệt đối nên state 1.0.0 của file ở thư mục gốc được tái sử dụng. File diff tạm nằm ở `%TEMP%\pipeline-script-sync`, được dọn khi thoát và file cũ hơn 1 ngày bị xoá.
- Nếu `FileSystemWatcher` báo tràn buffer, watcher in `[warn] watcher buffer overflow; scheduling a full rescan` và quét lại toàn bộ đệ quy ở vòng lặp kế tiếp.
- Nếu device token bị revoke hoặc không hợp lệ, watcher in cảnh báo `[auth] device token rejected ...` một lần, tiếp tục chạy với backoff và chỉ dùng token mới sau khi chạy lại `setup.ps1` rồi khởi động lại watcher.

Watcher yêu cầu Windows PowerShell 5.1+.

### 3.8 Cấu hình legacy (Jenkins user + API token)

Config 1.0.0 với `UserId` và `ApiTokenEnv` vẫn hoạt động, không cần device token. User Jenkins cần quyền **ADMINISTER**.

1. Tạo API token: avatar → **Security** → **Add new token** → đặt tên `script-sync`.
2. Đặt token vào biến môi trường (mở terminal mới sau khi set):

   ```powershell
   [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', '<TOKEN>', 'User')
   ```
3. Dùng config không có `TokenFile`:

   ```json
   {
     "JenkinsUrl": "http://localhost:8080/jenkins",
     "UserId": "admin",
     "ApiTokenEnv": "JENKINS_API_TOKEN",
     "WatchFolder": "C:\\work\\pipeline-scripts",
     "JobMap": {
       "deploy.groovy": "folder/deploy-job"
     },
     "DebounceMs": 2000,
     "RescanSec": 30
   }
   ```

   Nếu có cả `TokenFile` và `UserId`, watcher dùng device token và cảnh báo bỏ qua field legacy. Config legacy vẫn có watcher đệ quy, mapping theo đường dẫn tương đối và lần chạy đầu an toàn (không push).

Watcher cảnh báo nếu URL không phải localhost dùng HTTP thường vì API token đi trong header `Authorization`. Để chuyển sang device token, chạy `setup.ps1` rồi revoke device cũ (nếu có) hoặc xoá API token cũ trong Jenkins.
````

- [ ] **Step 3: Replace the REST API section**

Replace the section from `## 5. REST API (cho watcher hoặc tool khác)` up to (but not including) `## 6. Gợi ý trải nghiệm VS Code` with:

````markdown
## 5. REST API (cho watcher hoặc tool khác)

Base path: `/script-sync-api`

Hai loại xác thực:

- **Admin:** session Jenkins hoặc HTTP Basic với user + API token Jenkins. Request admin giữ nguyên mọi hành vi 1.0.0 và gọi được mọi endpoint.
- **Device token:** header `X-Script-Sync-Token: pss_...` do `/script-sync-api/enroll` trả về một lần. Device token chỉ gọi được `GET /jobs`, `GET /status`, `GET /pull`, `POST /report`; `push`, `dismiss`, `revoke` trả `403 FORBIDDEN`.

`POST /script-sync-api/enroll` cố ý không cần xác thực; mã enrollment một lần chính là credential. Các endpoint khác không cho anonymous; request không có session/Basic admin và không có device header hợp lệ giữ nguyên response `403` của Jenkins. Admin thắng khi cả hai cùng có mặt.

| Endpoint | Method | Auth | Body / Query | Trả về |
|---|---|---|---|---|
| `/script-sync-api/jobs` | GET | Admin hoặc device | – | danh sách job + `scriptHash`, `definitionType`, `actionableChanges`, số `pendingChanges` actionable |
| `/script-sync-api/status?job=X` | GET | Admin hoặc device | query `job` | hash, `definitionType`, số change actionable và mảng `actionableChanges` của 1 job |
| `/script-sync-api/pull?job=X` | GET | Admin hoặc device | query `job` | script hiện tại của job (`script`, `scriptHash`, `sandbox`, ...) |
| `/script-sync-api/report` | POST | Admin hoặc device | JSON `{jobFullName, script, localPath?, note?}` | `REPORTED`/`UNCHANGED` + unified diff; report từ device có `reportedBy` = `device:<tên>` |
| `/script-sync-api/enroll` | POST | Mã một lần | JSON `{code, deviceName}` | `200 ENROLLED` kèm `deviceId`, `deviceName`, `token`, `createdAt`; token chỉ hiện một lần |
| `/script-sync-api/revoke` | POST | Chỉ admin | JSON `{deviceId}` | `REVOKED` kèm `alreadyRevoked`, hoặc `404 DEVICE_NOT_FOUND` |
| `/script-sync-api/push` | POST | Chỉ admin | JSON `{id}` hoặc `{jobFullName, script}` | `APPLIED`/`STALE`/`UNCHANGED` hoặc mã lỗi; device token nhận `403 FORBIDDEN` |
| `/script-sync-api/dismiss` | POST | Chỉ admin | JSON `{id}` | `DISMISSED`; device token nhận `403 FORBIDDEN` |

Lưu ý:

- Các endpoint thay đổi state chỉ nhận **POST** với `Content-Type: application/json`; content type khác trả `415`, gọi GET bị từ chối. Body giới hạn 2 MB (`413 TOO_LARGE`); script giới hạn 1 MB và không được rỗng/toàn khoảng trắng.
- Mã lỗi HTTP: `400 BAD_REQUEST`, `401 UNAUTHORIZED` (device token sai/bị revoke) hoặc `INVALID_CODE`, `403 FORBIDDEN`, `404 JOB_NOT_FOUND`/`NOT_FOUND`/`DEVICE_NOT_FOUND`, `409` cho `NOT_ACTIONABLE`/`UNSUPPORTED`/`LIMIT_REACHED`/`DEVICE_LIMIT_REACHED`, `413 TOO_LARGE`, `429 TOO_MANY_ATTEMPTS` khi throttle enrollment (kèm `Retry-After`). Lỗi lưu trữ của enroll/revoke trả `500 ERROR`; các endpoint cũ giữ mapping `ERROR` kiểu 1.0.0 (`400`).
- Mã enrollment được chuẩn hoá bằng cách trim, bỏ dấu gạch/khoảng trắng và viết hoa; phải gồm 32 ký tự Crockford Base32 (`^[0-9A-HJKMNP-TV-Z]{32}$`), hết hạn sau 15 phút, dùng một lần. 10 lần thất bại trong 60 giây trả `429` kèm `Retry-After`.
- Jenkins chỉ lưu hash SHA-256 của device token và mã enrollment. Device token bắt đầu bằng `pss_` (47 ký tự, 256 bit) và chỉ trả về một lần ở `/enroll` với `Cache-Control: no-store`.
- `scriptHash` là SHA-256 hex lowercase trên UTF-8 bytes, khớp với watcher PowerShell kể cả tiếng Việt và CRLF/LF. `localPath`/`note` được cắt bớt theo giới hạn metadata của plugin.
- API được miễn CSRF crumb vì tự xác thực mọi request và mutation chỉ nhận JSON. Form dashboard (`generateCode`, `revoke-<id>`, `prune`, `push`, `dismiss`) vẫn dùng CSRF crumb.
- Không gửi token hoặc API token qua HTTP thường tới Jenkins không phải localhost.

Ví dụ:

```powershell
# Admin API token
$headers = @{ Authorization = 'Basic ' + [Convert]::ToBase64String([Text.Encoding]::ASCII.GetBytes('admin:API_TOKEN')) }
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/jobs' -Headers $headers

# Device token (setup.ps1 / enroll trả về một lần)
$tokenHeaders = @{ 'X-Script-Sync-Token' = '<pss_...>' }
Invoke-RestMethod -Uri 'http://localhost:8080/jenkins/script-sync-api/jobs' -Headers $tokenHeaders
```
````

- [ ] **Step 4: Update troubleshooting rows**

Replace the table rows under `## 7. Khắc phục sự cố` from `| Hiện tượng | Nguyên nhân / cách xử lý |` through the `java`/`mvn` and Maven OOM rows with:

```markdown
| Hiện tượng | Nguyên nhân / cách xử lý |
|---|---|
| `401 UNAUTHORIZED` / `[auth] device token rejected` | Device token đã bị revoke hoặc không hợp lệ. Tạo mã mới trong **Manage Jenkins → Script Sync**, chạy lại `setup.ps1`, rồi khởi động lại watcher. |
| `403 Forbidden` từ watcher | Với Basic auth legacy: API token sai/hết hạn hoặc user thiếu `ADMINISTER`. Với device token: reverse proxy có thể đang bỏ header `X-Script-Sync-Token` (kiểm tra cấu hình proxy) hoặc Jenkins trả trang access-denied. |
| `setup.ps1` báo token file cannot be decrypted | Token file DPAPI được copy từ user Windows hoặc máy khác. Chạy lại `setup.ps1` trên máy này với mã enrollment mới. |
| `setup.ps1` báo `INVALID_CODE` | Mã đã hết hạn (15 phút), đã dùng, hoặc bị mã mới thay thế. Tạo mã mới và thử lại. |
| `setup.ps1` báo `DEVICE_LIMIT_REACHED` | Đã có 100 device và không có device nào bị revoke. Revoke bớt device không dùng trong dashboard rồi tạo mã mới. |
| `setup.ps1` báo không tìm thấy Script Sync API | `JenkinsUrl` thiếu context path (ví dụ `/jenkins`) hoặc chưa cài plugin 2.0.0. |
| `[skip] job ... is not inline` | Job dùng "Pipeline script from SCM" — plugin chỉ hỗ trợ inline script. |
| `[skip] job '...' does not exist on Jenkins; not creating it.` | Job đích không tồn tại. Tạo job trên Jenkins hoặc sửa `JobMap`; watcher không bao giờ tạo job. |
| Watcher trả `404` | `JenkinsUrl` thiếu context path (ví dụ `/jenkins`) hoặc tên job trong `JobMap` sai. File lồng nhau suy ra `folder/sub/job` từ đường dẫn tương đối. |
| Banner không xuất hiện | Chưa có change ở trạng thái PENDING/STALE, user hiện tại không phải admin, hoặc change đã applied/dismissed; kiểm tra log watcher. |
| Watcher không thấy thay đổi | File phải nằm dưới `WatchFolder` và có đuôi `.groovy`; junction/symbolic link bị bỏ qua (cảnh báo một lần mỗi session). Sự kiện xoá/đổi tên cũng được xử lý. |
| Watcher lặp lại thay đổi local sau khi bị Dismiss | Hành vi có chủ đích: revision local đã bị dismiss được giữ lại và không report lại cho tới khi file đổi. |
| Watcher không tìm thấy config/token | Đảm bảo `watcher\config.json` và `TokenFile` tồn tại; với config legacy kiểm tra biến môi trường `ApiTokenEnv` có trong terminal hiện tại. |
| Lần chạy đầu report khác nhau thay vì push | Đúng thiết kế 2.0.0: watcher không push ở lần tiếp xúc đầu. Review pending change trong **Manage Jenkins → Script Sync**, hoặc dùng `-InitialPull` cho file đã tồn tại lúc khởi động nếu Jenkins là nguồn chuẩn. |
| `java`/`mvn` not found khi build | Cài JDK 17+ và Maven 3.9+, hoặc set `JAVA_HOME`/`MAVEN_HOME`; `build.ps1` chỉ tự load `%USERPROFILE%\tools\env.ps1` nếu máy bạn có file helper đó. |
| Maven OOM khi build | paging file nhỏ + RAM ít: dùng `-DforkCount=0` khi chạy test, và `-XX:+UseSerialGC`. |
```

- [ ] **Step 5: Update the code overview bullets**

Replace the bullet list under `## 8. Cấu trúc code (tham khảo nhanh)` with:

```markdown
- `PluginImpl` — lưu change, device và mã enrollment đang hoạt động vào `plugins/pipeline-script-sync.xml` (XStream), gom save theo từng nghiệp vụ, giới hạn dung lượng.
- `PendingChange` / `ChangeStatus` — model + vòng đời `PENDING → APPLIED | DISMISSED | STALE`.
- `SyncDevice` / `EnrollmentCode` — metadata device (hash token, revoke) và mã một lần (hash mã, hạn, đã dùng); không lưu secret thô.
- `SyncActor` — principal admin hoặc device truyền vào `SyncService`.
- `SyncAuthService` — tạo mã enrollment, băm, enroll, xác thực device, revoke, throttle thất bại và dọn dữ liệu.
- `ScriptSyncCrumbExclusion` — miễn CSRF crumb cho `/script-sync-api/*`.
- `DiffService` — unified + side-by-side diff (`java-diff-utils`); segment văn bản thô được Jelly escape đúng một lần.
- `SyncService` — nghiệp vụ: report actor-aware, push/pushScript/dismiss, serialize mutation, validate dùng chung, audit log, hash SHA-256.
- `ScriptSyncApi` — REST `UnprotectedRootAction` tại `/script-sync-api/*`; xác thực admin hoặc device, phân quyền endpoint, mutation chỉ POST, validate JSON/kích thước, `enroll`, `revoke`.
- `SyncDashboard` (ManagementLink) — trang tại `/manage/script-sync/` với enrollment, trang mã một lần, bảng/revoke device, filter, prune, diff chi tiết và push/dismiss.
- `SyncBannerDecorator` (PageDecorator) — banner toàn trang, chỉ hiển thị cho admin.
- `SyncActionFactory` + `SyncBadgeAction` — link "Script Sync (n)" trên từng job, chỉ đếm change actionable.
- `watcher/setup.ps1` — wizard đăng ký thiết bị trên Windows (token DPAPI, backup config, kiểm tra kết nối).
- `watcher/watcher.ps1` — FileSystemWatcher + máy trạng thái 2 chiều có lưu state (report/pull/conflict/dismiss), xác thực device token hoặc legacy Basic, mapping đệ quy, lần chạy đầu an toàn.
- `build.ps1` / `build.bat` — build một lệnh, xuất artifact `.hpi` có version trong `target/` và `dist/`.
```

- [ ] **Step 6: Commit**

```powershell
git add docs/USAGE.md
git commit -m "docs: mirror device enrollment and recursive watcher docs in Vietnamese usage guide"
```

---

### Task 28: Add the 2.0.0 entry to `CHANGELOG.md`

**Files:**
- Modify: `CHANGELOG.md`

- [ ] **Step 1: Add the 2.0.0 release section**

In `CHANGELOG.md`, replace:

```markdown
## [Unreleased]

## [1.0.0] - 2026-12-16
```

with:

```markdown
## [Unreleased]

## [2.0.0] - 2026-12-17

Device onboarding and safer first-run sync (Phase A).

### Added

- One-time device enrollment codes generated from **Manage Jenkins → Script Sync** (15-minute lifetime, single use, 160-bit Crockford Base32, hash-only storage).
- Per-device tokens (`pss_` + 32 random bytes, 256-bit, hash-only storage) returned once by `POST /script-sync-api/enroll` with `Cache-Control: no-store`.
- `watcher/setup.ps1` interactive Windows wizard: validates inputs, prompts for the code with `Read-Host -AsSecureString`, enrolls, tests the token, backs up existing config/token files, stores the token with Windows DPAPI in `<config>.token`, and writes the new-style config.
- Device authentication via the `X-Script-Sync-Token` header and a device-only endpoint set (`GET /jobs`, `GET /status`, `GET /pull`, `POST /report`; `push`, `dismiss`, and `revoke` return `403 FORBIDDEN`).
- `POST /script-sync-api/revoke` and a **Revoke** action in the dashboard device table (immediate revocation; `<config>.token` files and enrollment/revocation timestamps are shown as `ACTIVE`/`REVOKED`).
- **Device enrollment** section in the Script Sync dashboard with a one-time code page showing the code, expiry, Jenkins root URL, and copy-ready setup command.
- Recursive `WatchFolder` watching (`IncludeSubdirectories = $true`, reparse points skipped with one warning per session), relative-path job mapping (`team/app/deploy.groovy` → `team/app/deploy`), and root-only legacy flat `JobMap` keys.
- Safe first-run behavior: no first-run push, no job creation, seed on matching hash, report a pending change on differing hash, explicit skip logs for missing/non-inline jobs, and `-InitialPull` limited to files present at watcher startup.
- Enrollment failure throttle (10 failures per 60 seconds, `429 TOO_MANY_ATTEMPTS` with `Retry-After`).
- New Java tests: `DeviceEnrollmentTest`, `DeviceAuthApiTest`, and `SyncDashboardSetupUiTest`, plus the existing integration suite.

### Changed

- Plugin and watcher version bumped to **2.0.0**; Maven builds `pipeline-script-sync-2.0.0.hpi` and `build.ps1` adds it to `dist/` while preserving `dist/pipeline-script-sync-1.0.0.hpi`.
- Watcher supports two config styles: device-token style (`JenkinsUrl`, `WatchFolder`, `TokenFile`, optional `JobMap`, `DebounceMs`, `RescanSec`) and legacy admin style (`UserId`, `ApiTokenEnv`). When both are present, device auth is used and a warning notes the legacy fields are ignored.
- Watcher state version is `2.0.0`; state keys remain absolute paths so 1.0.0 state for root-level files is reused. Logs use relative paths, and skip/error lines are de-duplicated per file and reason per session.
- `FileSystemWatcher.Error` is handled: a buffer overflow schedules a full recursive rescan.
- `README.md` and `docs/USAGE.md` were restructured around device enrollment, recursive mapping, safe first run, the API auth matrix, and a separate legacy setup section.
- `watcher/config.sample.json` now uses the device-token style with a nested `JobMap` example.

### Security

- Only SHA-256 hashes of device tokens and enrollment codes are persisted; raw secrets never appear in the plugin XML, watcher config, state file, logs, or audit lines.
- Enrollment codes expire after 15 minutes and are single-use; failed attempts are throttled; error messages do not reveal which check failed.
- Device tokens are limited to reading pipeline scripts and reporting pending changes; they cannot push, dismiss, revoke, generate codes, or open the dashboard.
- Token and code hash comparisons use `MessageDigest.isEqual` over decoded bytes, and device lookup iterates active devices rather than using a hash-map lookup.
- Device token files are encrypted with Windows DPAPI (current user, current machine) and are not portable; the watcher fails closed with a clear error if decryption fails.
- `ScriptSyncCrumbExclusion` exempts `/script-sync-api/*` from browser CSRF crumbs; the API authenticates every request itself and mutating endpoints accept JSON only, while dashboard forms keep CSRF crumbs.
- Device names reject control characters; device revocation is persisted before the response is sent and re-checked before a device-triggered report mutation.
- `.gitignore` ignores watcher state files and timestamped config/token backups.

### Upgrade notes

- Existing 1.0.0 watcher configs (`UserId` + `ApiTokenEnv`) keep working with admin Basic auth; no device token is required.
- Existing endpoint response shapes and status codes for admin requests are unchanged.
- The watcher no longer pushes on first run. A first run with a local file that differs from Jenkins now creates a pending change for review instead of overwriting the job. Use `-InitialPull` only when Jenkins is authoritative for the files present at startup.
- To adopt device tokens, generate a code in **Manage Jenkins → Script Sync** and run `setup.ps1`; existing dashboard URLs and admin API automation remain compatible.

## [1.0.0] - 2026-12-16
```

- [ ] **Step 2: Update the comparison links**

Replace:

```markdown
[Unreleased]: https://github.com/dthieu125/JenkinsPipelineSync/compare/v1.0.0...HEAD
[1.0.0]: https://github.com/dthieu125/JenkinsPipelineSync/releases/tag/v1.0.0
```

with:

```markdown
[Unreleased]: https://github.com/dthieu125/JenkinsPipelineSync/compare/v2.0.0...HEAD
[2.0.0]: https://github.com/dthieu125/JenkinsPipelineSync/releases/tag/v2.0.0
[1.0.0]: https://github.com/dthieu125/JenkinsPipelineSync/releases/tag/v1.0.0
```

- [ ] **Step 3: Verify the 1.0.0 section is unchanged and 2.0.0 is present**

Run:

```powershell
Select-String -Path 'CHANGELOG.md' -Pattern '^## \[2\.0\.0\]|^## \[1\.0\.0\]|^\[2\.0\.0\]:|^\[1\.0\.0\]:' | ForEach-Object { $_.Line }
```

Expected output contains `## [2.0.0] - 2026-12-17`, `## [1.0.0] - 2026-12-16`, and both comparison link lines.

- [ ] **Step 4: Commit**

```powershell
git add CHANGELOG.md
git commit -m "docs: add 2.0.0 changelog entry"
```

---

### Task 29: Manual PowerShell verification matrix

**Files:** none (manual verification; do not commit code changes in this task)

This repository has no PowerShell test harness. Run these checks on Windows 10 or 11 with Windows PowerShell 5.1 and a dev Jenkins started from `pipeline-script-sync/` with `mvn hpi:run` at `http://localhost:8080/jenkins/`. Sign in to Jenkins as an administrator for the dashboard steps. If any check fails, fix the responsible task before continuing.

- [ ] **Check 1 — Fresh enrollment**

  1. In **Manage Jenkins → Script Sync**, click **Generate enrollment code** and copy the code.
  2. Run `powershell -ExecutionPolicy Bypass -File .\watcher\setup.ps1 -JenkinsUrl "http://localhost:8080/jenkins"` from the repository root; enter the code, a watch folder, and device name `WORKSTATION-01` when prompted.

  Expected: `Device enrollment complete.` and exit code 0; `watcher\config.json` and `watcher\config.json.token` exist; the token file contains hex ciphertext and not `pss_`; the config contains `JenkinsUrl`, `WatchFolder`, `TokenFile`, and no token value; the dashboard lists `WORKSTATION-01` as `ACTIVE`.

- [ ] **Check 2 — Code is one-time**

  Run `setup.ps1` again with the same enrollment code (answer `y` at the replace prompt so the request is attempted).

  Expected: `[error] The enrollment code is invalid, expired, or already used. Generate a new code in Manage Jenkins -> Script Sync.` and exit code 1.

- [ ] **Check 3 — Expired code**

  Generate a code and wait 15 minutes, then run `setup.ps1` with it.

  Expected: the same `INVALID_CODE` message and exit code 1.

- [ ] **Check 4 — Config backup and confirmation**

  Run `setup.ps1` twice on an existing config. On the first run answer `n` to `The config file exists. Replace it? A backup will be saved beside it [y/N]`; on the second run answer `y` (or pass `-Force`).

  Expected: answering `n` exits with code 1 and leaves `config.json` unchanged and no new device; accepting creates `config.json.bak-yyyyMMdd-HHmmss` (and `config.json.token.bak-yyyyMMdd-HHmmss` when a token already existed) and replaces the config.

- [ ] **Check 5 — Wrong URL / token test failure**

  Run `setup.ps1 -JenkinsUrl "http://localhost:8080/jenkins/"` with the trailing slash removed automatically, then run it again with `-JenkinsUrl "http://localhost:8080"` (missing `/jenkins` context path). Use a fresh code each time. (The second run consumes the code on enroll if the URL still reaches Jenkins; observe the error before any file write.)

  Expected: the URL missing the context path prints `[error] Jenkins did not find the Script Sync API at the configured URL. Check that JenkinsUrl includes the context path (for example /jenkins) and that plugin 2.0.0 is installed.` and exits 1; no config/token file is written by the failing run.

- [ ] **Check 6 — Recursive mapping**

  Create `team\app\deploy.groovy` under the watch folder and a Jenkins folder job named `team/app/deploy` with inline script content, then start the watcher with `powershell -ExecutionPolicy Bypass -File .\watcher\watcher.ps1 -Config .\watcher\config.json`.

  Expected: logs include `[map] 'team/app/deploy.groovy' -> job 'team/app/deploy'.` once, and either `[seed]` or `[report] initial difference` referencing `team/app/deploy.groovy` and job `team/app/deploy`.

- [ ] **Check 7 — Missing job**

  Add `ghost.groovy` with no matching Jenkins job.

  Expected: `[skip] job 'ghost' does not exist on Jenkins; not creating it.` once per session; no job is created; editing the file again and waiting for rescan does not repeat the skip line.

- [ ] **Check 8 — First run with a difference**

  Edit a local file so it differs from an existing inline job, delete `watcher\config.json.state.json`, and start the watcher without `-InitialPull`.

  Expected: `[report] initial difference for '<relative path>' -> job '<job>'; waiting for review.`; a pending change appears in **Manage Jenkins → Script Sync**; the local file and Jenkins script are unchanged.

- [ ] **Check 9 — First run with same content**

  Use identical local and Jenkins content with no state file.

  Expected: `[seed] '<relative path>' already matches job '<job>'; no action.` and no pending change.

- [ ] **Check 10 — `-InitialPull`**

  Use a local file that differs from Jenkins, delete the state file, and start the watcher with `-InitialPull`.

  Expected: `[pull] initial sync of '<relative path>' from job '<job>'.`; the local file matches Jenkins and preserves whether it had a UTF-8 BOM.

- [ ] **Check 11 — New file with `-InitialPull`**

  Keep the watcher running with `-InitialPull`, then create a new local `.groovy` file that differs from an existing inline job.

  Expected: the new file is reported (`[report]`), not overwritten.

- [ ] **Check 12 — Revocation**

  While the watcher is running, click **Revoke** next to the device in the dashboard and edit a local file.

  Expected: dashboard row shows `REVOKED` with timestamp and admin id; watcher logs `[error] ... failed (HTTP 401): ...` and one `[auth] device token rejected (revoked or invalid). Re-run setup.ps1 with a new enrollment code, then restart the watcher.` hint; subsequent syncs fail with 401 until you enroll a new device with a new code, update the token file via `setup.ps1`, and restart the watcher.

- [ ] **Check 13 — Legacy config**

  Use a config with `UserId` and `ApiTokenEnv` (no `TokenFile`) and a valid admin API token.

  Expected: startup banner shows `Auth : legacy Basic`; the watcher syncs normally and does not require a device token. Adding `TokenFile` alongside `UserId` prints a warning that legacy fields are ignored and uses the device token.

- [ ] **Check 14 — Token portability**

  Copy `config.json.token` to another Windows user account or machine and run the watcher there.

  Expected: clear message that the token file cannot be decrypted and to run `setup.ps1` again; no stack trace containing token text.

- [ ] **Check 15 — Nested rename and delete**

  While the watcher is running, rename and delete nested `.groovy` files.

  Expected: logs use relative paths; deleting removes the absolute state key; renaming reconciles old and new paths; no stale temp diff files remain under `%TEMP%\pipeline-script-sync` after exit.

- [ ] **Check 16 — Setup UI and dashboard regression**

  In **Manage Jenkins → Script Sync**, verify the **Device enrollment** section appears above the review table, a generated code page shows the code/setup command/Back link, the device table shows Name/Device ID/Created/Created by/Last used/Status/Action, revoked rows have no Revoke button, and `?status=PENDING` plus the prune and change-detail push/dismiss flows still work.

  Expected: all controls behave as described; no existing review workflow regression.

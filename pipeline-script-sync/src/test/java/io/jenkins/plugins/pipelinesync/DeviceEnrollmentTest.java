package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

/**
 * Service-level tests for enrollment codes, device tokens, bounds and revocation.
 */
public class DeviceEnrollmentTest {

    @Rule
    public JenkinsRule r = new JenkinsRule();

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
        // "device:" + 128-char name = 135 characters, preserved in full.
        assertEquals("device:" + longName, device.getReportedBy());
        assertEquals(135, device.getReportedBy().length());
        assertEquals("device:nnnnnnnn", SyncActor.device("dev-2", "nnnnnnnn").getReportedBy());
        assertEquals("device=dev-1 name=" + longName, device.getAuditLabel());

        StringBuilder overlongName = new StringBuilder();
        for (int i = 0; i < 200; i++) {
            overlongName.append('m');
        }
        SyncActor truncated = SyncActor.device("dev-3", overlongName.toString());
        assertTrue(truncated.getReportedBy().startsWith("device:"));
        assertEquals(160, truncated.getReportedBy().length());
    }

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

        // hudson.Plugin writes its config XML to $JENKINS_HOME/<shortName>.xml.
        File xmlFile = new File(r.jenkins.getRootDir(), "pipeline-script-sync.xml");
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
        assertEquals("BAD_REQUEST",
                SyncAuthService.enroll(code, "bad\u2028name", "127.0.0.1").getString("status"));
        assertEquals("BAD_REQUEST",
                SyncAuthService.enroll(code, "bad\u2029name", "127.0.0.1").getString("status"));
        assertEquals("BAD_REQUEST", SyncAuthService.enroll("short", "DEV", "127.0.0.1").getString("status"));
        // Malformed values and bad names must neither consume the code nor count as failures.
        JSONObject ok = SyncAuthService.enroll(code, "Máy-Ω", "127.0.0.1");
        assertEquals("ENROLLED", ok.getString("status"));
        assertEquals("Máy-Ω", ok.getString("deviceName"));

        String code2 = SyncAuthService.createEnrollmentCode("admin").getString("code");
        assertEquals("BAD_REQUEST", SyncAuthService.enroll(code2, repeat('n', 129), "127.0.0.1").getString("status"));
        assertEquals("ENROLLED", SyncAuthService.enroll(code2, "ok", "127.0.0.1").getString("status"));
    }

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
        assertEquals("BAD_REQUEST", SyncAuthService.revoke(repeat('x', 65), "admin").getString("status"));
    }

    @Test
    public void sanitizeForLogStripsControlAndLineSeparatorsAndBoundsLength() {
        assertEquals("a?b?c?d?", SyncAuthService.sanitizeForLog("a\nb\u2028c\u2029d\r"));
        assertEquals("", SyncAuthService.sanitizeForLog(null));
        assertEquals(128, SyncAuthService.sanitizeForLog(repeat('x', 200)).length());
    }

    @Test
    public void concurrentEnrollWithSameCodeYieldsExactlyOneSuccess() throws Exception {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Callable<JSONObject> task = () -> {
            ready.countDown();
            go.await(5, TimeUnit.SECONDS);
            return SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1");
        };
        try {
            Future<JSONObject> first = pool.submit(task);
            Future<JSONObject> second = pool.submit(task);
            assertTrue("workers did not start", ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            JSONObject resultA = first.get(30, TimeUnit.SECONDS);
            JSONObject resultB = second.get(30, TimeUnit.SECONDS);

            int enrolled = 0;
            int invalid = 0;
            for (JSONObject result : new JSONObject[] {resultA, resultB}) {
                String status = result.getString("status");
                if ("ENROLLED".equals(status)) {
                    enrolled++;
                } else if ("INVALID_CODE".equals(status)) {
                    invalid++;
                }
            }
            assertEquals("exactly one request must enroll", 1, enrolled);
            assertEquals("the other request must be rejected", 1, invalid);
            assertEquals(1, PluginImpl.get().deviceCount());
        } finally {
            pool.shutdownNow();
        }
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

    @Test
    public void successfulEnrollmentClearsFailureHistory() {
        String wrong = "AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG-HHHH";
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        for (int i = 0; i < SyncAuthService.MAX_ENROLLMENT_FAILURES - 1; i++) {
            assertEquals("INVALID_CODE", SyncAuthService.enroll(wrong, "DEV", "127.0.0.1").getString("status"));
        }
        assertEquals("ENROLLED", SyncAuthService.enroll(code, "DEV", "127.0.0.1").getString("status"));

        // The nine prior failures were cleared, so one new mistake does not
        // leave the admin one mistype from lockout.
        String nextCode = SyncAuthService.createEnrollmentCode("admin").getString("code");
        assertEquals("INVALID_CODE", SyncAuthService.enroll(wrong, "DEV2", "127.0.0.1").getString("status"));
        assertEquals("ENROLLED", SyncAuthService.enroll(nextCode, "DEV2", "127.0.0.1").getString("status"));
    }

    @Test
    public void enrollmentThrottleWindowExpires() {
        String wrong = "AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG-HHHH";
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        long now = System.currentTimeMillis();
        for (int i = 0; i < SyncAuthService.MAX_ENROLLMENT_FAILURES; i++) {
            assertEquals("INVALID_CODE",
                    SyncAuthService.enroll(wrong, "DEV", "127.0.0.1", now).getString("status"));
        }
        assertEquals("TOO_MANY_ATTEMPTS",
                SyncAuthService.enroll(code, "DEV", "127.0.0.1", now + 1).getString("status"));
        assertEquals("ENROLLED", SyncAuthService.enroll(code, "DEV", "127.0.0.1",
                now + SyncAuthService.FAILED_ENROLLMENT_WINDOW_MS).getString("status"));
    }

    private static String repeat(char c, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            sb.append(c);
        }
        return sb.toString();
    }
}

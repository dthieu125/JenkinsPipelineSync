package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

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
}

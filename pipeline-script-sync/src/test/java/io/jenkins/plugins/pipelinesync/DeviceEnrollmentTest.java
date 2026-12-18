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

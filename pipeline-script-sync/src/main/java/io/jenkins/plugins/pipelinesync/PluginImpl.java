package io.jenkins.plugins.pipelinesync;

import hudson.Plugin;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Logger;

/**
 * Root of the plugin: persists pending changes in the plugin config XML
 * (JENKINS_HOME/plugins/pipeline-script-sync.xml) and exposes lookup helpers.
 *
 * <p>Mutating methods only change the in-memory map; callers are responsible
 * for calling {@link #save()} once per business operation so that a single
 * request does not trigger multiple full XML writes. A failed save propagates
 * as {@link java.io.IOException} instead of being silently swallowed.</p>
 */
public class PluginImpl extends Plugin {

    private static final Logger LOGGER = Logger.getLogger(PluginImpl.class.getName());

    private Map<String, PendingChange> changes = new LinkedHashMap<>();
    /** Enrolled devices, capped at 100 including revoked entries. */
    private List<SyncDevice> devices = new ArrayList<>();
    /** The single active or last-used enrollment code, hash-only. */
    private EnrollmentCode enrollmentCode;

    public PluginImpl() {
    }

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

    /** Returns an immutable snapshot of all tracked changes. */
    public synchronized Map<String, PendingChange> getChanges() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(changes));
    }

    public synchronized PendingChange get(String id) {
        return changes.get(id);
    }

    /** Adds or replaces a change in memory without writing the config XML. */
    public synchronized void putNoSave(PendingChange change) {
        changes.put(change.getId(), change);
    }

    /** Removes a change from memory without writing the config XML. */
    public synchronized boolean removeNoSave(String id) {
        return changes.remove(id) != null;
    }

    public synchronized List<PendingChange> list() {
        List<PendingChange> result = new ArrayList<>(changes.values());
        result.sort(Comparator.comparingLong(PendingChange::getReportedAt).reversed());
        return Collections.unmodifiableList(result);
    }

    public synchronized List<PendingChange> listForJob(String jobFullName) {
        List<PendingChange> result = new ArrayList<>();
        for (PendingChange c : changes.values()) {
            if (c.getJobFullName() != null && c.getJobFullName().equals(jobFullName)) {
                result.add(c);
            }
        }
        result.sort(Comparator.comparingLong(PendingChange::getReportedAt).reversed());
        return result;
    }

    /** Changes that still require reviewer action (PENDING or STALE). */
    public synchronized List<PendingChange> listActionableForJob(String jobFullName) {
        List<PendingChange> result = new ArrayList<>();
        for (PendingChange c : changes.values()) {
            if (c.getJobFullName() != null && c.getJobFullName().equals(jobFullName) && isActionable(c)) {
                result.add(c);
            }
        }
        result.sort(Comparator.comparingLong(PendingChange::getReportedAt).reversed());
        return result;
    }

    public synchronized int actionableCountForJob(String jobFullName) {
        int count = 0;
        for (PendingChange c : changes.values()) {
            if (c.getJobFullName() != null && c.getJobFullName().equals(jobFullName) && isActionable(c)) {
                count++;
            }
        }
        return count;
    }

    public synchronized int pendingCount() {
        int count = 0;
        for (PendingChange c : changes.values()) {
            if (isActionable(c)) {
                count++;
            }
        }
        return count;
    }

    public synchronized boolean hasActionable() {
        return pendingCount() > 0;
    }

    /**
     * Removes expired APPLIED/DISMISSED entries from memory.
     *
     * @return true when the map was modified and needs to be saved.
     */
    public synchronized boolean pruneOldEntries(long maxAgeMs) {
        long cutoff = System.currentTimeMillis() - maxAgeMs;
        boolean modified = false;
        Iterator<PendingChange> it = changes.values().iterator();
        while (it.hasNext()) {
            PendingChange c = it.next();
            if (isTerminal(c) && c.getUpdatedAt() < cutoff) {
                it.remove();
                modified = true;
            }
        }
        return modified;
    }

    /**
     * Removes the oldest terminal entries until the map size is at most
     * {@code maxSize}. Never removes actionable entries.
     *
     * @return true when the map was modified and needs to be saved.
     */
    public synchronized boolean trimTerminalToSize(int maxSize) {
        boolean modified = false;
        while (changes.size() > maxSize) {
            PendingChange oldestTerminal = null;
            for (PendingChange c : changes.values()) {
                if (isTerminal(c)
                        && (oldestTerminal == null || c.getReportedAt() < oldestTerminal.getReportedAt())) {
                    oldestTerminal = c;
                }
            }
            if (oldestTerminal == null) {
                break;
            }
            changes.remove(oldestTerminal.getId());
            modified = true;
        }
        return modified;
    }

    /** Total number of characters currently held in stored script snapshots. */
    public synchronized long totalScriptChars() {
        long total = 0;
        for (PendingChange c : changes.values()) {
            if (c.getOldScript() != null) {
                total += c.getOldScript().length();
            }
            if (c.getProposedScript() != null) {
                total += c.getProposedScript().length();
            }
        }
        return total;
    }

    /** @return total number of tracked changes. */
    public synchronized int size() {
        return changes.size();
    }

    /**
     * Unmodifiable snapshot list of the live device entries (elements are not
     * copied): active devices first, then revoked, each newest first.
     */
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
            if (Objects.equals(devices.get(i).getId(), device.getId())) {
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

    public static boolean isActionable(PendingChange c) {
        return c.getStatus() == ChangeStatus.PENDING || c.getStatus() == ChangeStatus.STALE;
    }

    public static boolean isTerminal(PendingChange c) {
        return c.getStatus() == ChangeStatus.APPLIED || c.getStatus() == ChangeStatus.DISMISSED;
    }

    public static PluginImpl get() {
        return (PluginImpl) jenkins.model.Jenkins.get().getPlugin("pipeline-script-sync");
    }
}

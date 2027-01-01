package io.jenkins.plugins.pipelinesync;

import hudson.Plugin;
import java.io.IOException;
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

    public static final int DEFAULT_HISTORY_MAX_VERSIONS_PER_JOB = 50;
    public static final int MIN_HISTORY_MAX_VERSIONS_PER_JOB = 1;
    public static final int MAX_HISTORY_MAX_VERSIONS_PER_JOB = 500;
    public static final long DEFAULT_HISTORY_MAX_TOTAL_CHARS = 16L * 1024 * 1024;
    public static final long MIN_HISTORY_MAX_TOTAL_CHARS = 1024L * 1024;
    public static final long MAX_HISTORY_MAX_TOTAL_CHARS = 64L * 1024 * 1024;
    public static final int DEFAULT_HISTORY_RETENTION_DAYS = 90;
    public static final int MIN_HISTORY_RETENTION_DAYS = 1;
    public static final int MAX_HISTORY_RETENTION_DAYS = 3650;
    public static final int DEFAULT_DRIFT_CHECK_INTERVAL_MINUTES = 15;
    public static final int MIN_DRIFT_CHECK_INTERVAL_MINUTES = 1;
    public static final int MAX_DRIFT_CHECK_INTERVAL_MINUTES = 1440;
    public static final int MAX_DRIFT_ALERTS = 500;

    private Map<String, PendingChange> changes = new LinkedHashMap<>();
    /** Enrolled devices, capped at 100 including revoked entries. */
    private List<SyncDevice> devices = new ArrayList<>();
    /** The single active or last-used enrollment code, hash-only. */
    private EnrollmentCode enrollmentCode;
    /** Per-job applied-version history; each list is sorted oldest revision first. */
    private Map<String, List<ScriptVersion>> history = new LinkedHashMap<>();
    private int historyMaxVersionsPerJob = DEFAULT_HISTORY_MAX_VERSIONS_PER_JOB;
    private long historyMaxTotalChars = DEFAULT_HISTORY_MAX_TOTAL_CHARS;
    private int historyRetentionDays = DEFAULT_HISTORY_RETENTION_DAYS;
    /** Drift alerts, newest first when listed; capped at MAX_DRIFT_ALERTS. */
    private List<DriftAlert> driftAlerts = new ArrayList<>();
    private int driftCheckIntervalMinutes = DEFAULT_DRIFT_CHECK_INTERVAL_MINUTES;
    private long lastDriftCheckAt = System.currentTimeMillis();
    private transient IOException saveFailureForTests;

    public PluginImpl() {
    }

    @Override
    public void start() throws Exception {
        load();
        clearStaleEnrollmentCode();
        LOGGER.info(this::startupSummary);
    }

    private synchronized String startupSummary() {
        return "Pipeline Script Sync loaded with " + changes.size() + " tracked change(s), "
                + totalHistoryCount() + " history version(s) and " + devices.size() + " device(s)";
    }

    @Override
    public void load() throws java.io.IOException {
        super.load();
        normalizeLoadedState();
    }

    synchronized void normalizeLoadedState() {
        if (changes == null) {
            changes = new LinkedHashMap<>();
        }
        if (devices == null) {
            devices = new ArrayList<>();
        }
        if (history == null) {
            history = new LinkedHashMap<>();
        }
        if (driftAlerts == null) {
            driftAlerts = new ArrayList<>();
        }
        driftAlerts.removeIf(java.util.Objects::isNull);
        if (driftCheckIntervalMinutes < MIN_DRIFT_CHECK_INTERVAL_MINUTES
                || driftCheckIntervalMinutes > MAX_DRIFT_CHECK_INTERVAL_MINUTES) {
            driftCheckIntervalMinutes = DEFAULT_DRIFT_CHECK_INTERVAL_MINUTES;
        }
        if (lastDriftCheckAt <= 0L) {
            lastDriftCheckAt = System.currentTimeMillis();
        }
        history.entrySet().removeIf(e -> e.getKey() == null || e.getValue() == null);
        for (List<ScriptVersion> list : history.values()) {
            list.removeIf(java.util.Objects::isNull);
        }
        if (historyMaxVersionsPerJob < MIN_HISTORY_MAX_VERSIONS_PER_JOB
                || historyMaxVersionsPerJob > MAX_HISTORY_MAX_VERSIONS_PER_JOB) {
            historyMaxVersionsPerJob = DEFAULT_HISTORY_MAX_VERSIONS_PER_JOB;
        }
        if (historyMaxTotalChars < MIN_HISTORY_MAX_TOTAL_CHARS
                || historyMaxTotalChars > MAX_HISTORY_MAX_TOTAL_CHARS) {
            historyMaxTotalChars = DEFAULT_HISTORY_MAX_TOTAL_CHARS;
        }
        if (historyRetentionDays < MIN_HISTORY_RETENTION_DAYS
                || historyRetentionDays > MAX_HISTORY_RETENTION_DAYS) {
            historyRetentionDays = DEFAULT_HISTORY_RETENTION_DAYS;
        }
    }

    @Override
    public synchronized void save() throws IOException {
        if (saveFailureForTests != null) {
            IOException e = saveFailureForTests;
            saveFailureForTests = null;
            throw e;
        }
        super.save();
    }

    synchronized void failNextSaveForTests(IOException failure) {
        this.saveFailureForTests = failure;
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

    public synchronized int getHistoryMaxVersionsPerJob() {
        return historyMaxVersionsPerJob;
    }

    public synchronized long getHistoryMaxTotalChars() {
        return historyMaxTotalChars;
    }

    public synchronized int getHistoryRetentionDays() {
        return historyRetentionDays;
    }

    public synchronized void setHistoryLimitsNoSave(int maxVersions, long maxTotalChars, int retentionDays) {
        this.historyMaxVersionsPerJob = maxVersions;
        this.historyMaxTotalChars = maxTotalChars;
        this.historyRetentionDays = retentionDays;
    }

    public synchronized int getDriftCheckIntervalMinutes() {
        return driftCheckIntervalMinutes;
    }

    public synchronized void setDriftCheckIntervalMinutesNoSave(int minutes) {
        this.driftCheckIntervalMinutes = minutes;
    }

    public synchronized long getLastDriftCheckAt() {
        return lastDriftCheckAt;
    }

    public synchronized void setLastDriftCheckAtNoSave(long timestamp) {
        this.lastDriftCheckAt = timestamp;
    }

    /** Newest-first copy of drift alerts. */
    public synchronized List<DriftAlert> listDriftAlerts() {
        List<DriftAlert> copy = new ArrayList<>(driftAlerts);
        copy.sort((a, b) -> Long.compare(b.getDetectedAt(), a.getDetectedAt()));
        return Collections.unmodifiableList(copy);
    }

    public synchronized DriftAlert findDriftAlert(String id) {
        if (id == null) {
            return null;
        }
        for (DriftAlert alert : driftAlerts) {
            if (id.equals(alert.getId())) {
                return alert;
            }
        }
        return null;
    }

    public synchronized void addDriftAlertNoSave(DriftAlert alert) {
        if (alert == null) {
            return;
        }
        driftAlerts.add(alert);
        while (driftAlerts.size() > MAX_DRIFT_ALERTS) {
            driftAlerts.remove(0);
        }
    }

    /** True when an unacknowledged alert already exists for this job and actual hash. */
    public synchronized boolean hasUnacknowledgedDrift(String jobFullName, String actualHash) {
        for (DriftAlert alert : driftAlerts) {
            if (!alert.isAcknowledged()
                    && Objects.equals(jobFullName, alert.getJobFullName())
                    && Objects.equals(actualHash, alert.getActualHash())) {
                return true;
            }
        }
        return false;
    }

    public synchronized int unacknowledgedDriftCount() {
        int count = 0;
        for (DriftAlert alert : driftAlerts) {
            if (!alert.isAcknowledged()) {
                count++;
            }
        }
        return count;
    }

    /** Newest-first copy of one job's history. */
    public synchronized List<ScriptVersion> listHistory(String jobFullName) {
        if (jobFullName == null) {
            return Collections.emptyList();
        }
        List<ScriptVersion> list = history.get(jobFullName);
        if (list == null) {
            return Collections.emptyList();
        }
        List<ScriptVersion> copy = new ArrayList<>(list);
        copy.sort((a, b) -> Long.compare(b.getRevision(), a.getRevision()));
        return Collections.unmodifiableList(copy);
    }

    public synchronized ScriptVersion findHistoryVersion(String id) {
        if (id == null) {
            return null;
        }
        for (List<ScriptVersion> list : history.values()) {
            for (ScriptVersion v : list) {
                if (id.equals(v.getId())) {
                    return v;
                }
            }
        }
        return null;
    }

    public synchronized void addHistoryVersionNoSave(ScriptVersion version) {
        if (version == null || version.getJobFullName() == null) {
            return;
        }
        history.computeIfAbsent(version.getJobFullName(), k -> new ArrayList<>()).add(version);
        history.get(version.getJobFullName()).sort((a, b) -> Long.compare(a.getRevision(), b.getRevision()));
    }

    public synchronized List<String> historyJobNames() {
        List<String> names = new ArrayList<>(history.keySet());
        Collections.sort(names);
        return Collections.unmodifiableList(names);
    }

    public synchronized int totalHistoryCount() {
        int n = 0;
        for (List<ScriptVersion> list : history.values()) {
            n += list.size();
        }
        return n;
    }

    public synchronized long totalHistoryChars() {
        long n = 0;
        for (List<ScriptVersion> list : history.values()) {
            for (ScriptVersion v : list) {
                n += v.getScriptChars();
            }
        }
        return n;
    }

    /**
     * Applies age retention, per-job version cap, and global char cap.
     *
     * @param protectedVersionId version just added; never removed by the total-char pass
     * @return true when any version was removed
     */
    public synchronized boolean pruneHistoryNoSave(String protectedVersionId, long now) {
        boolean modified = false;
        long cutoff = now - historyRetentionDays * 24L * 3600L * 1000L;
        for (Iterator<Map.Entry<String, List<ScriptVersion>>> it = history.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, List<ScriptVersion>> entry = it.next();
            List<ScriptVersion> list = entry.getValue();
            list.removeIf(Objects::isNull);
            list.sort((a, b) -> Long.compare(a.getRevision(), b.getRevision()));
            if (list.size() > 1) {
                int removeCount = 0;
                while (removeCount < list.size() - 1 && list.get(removeCount).getTimestamp() < cutoff) {
                    removeCount++;
                }
                if (removeCount > 0) {
                    list.subList(0, removeCount).clear();
                    modified = true;
                }
            }
            if (list.size() > historyMaxVersionsPerJob) {
                list.subList(0, list.size() - historyMaxVersionsPerJob).clear();
                modified = true;
            }
            if (list.isEmpty()) {
                it.remove();
            }
        }
        while (totalHistoryChars() > historyMaxTotalChars) {
            String removeJob = null;
            ScriptVersion removeVersion = null;
            for (Map.Entry<String, List<ScriptVersion>> entry : history.entrySet()) {
                for (ScriptVersion candidate : entry.getValue()) {
                    if (candidate.getId() != null && candidate.getId().equals(protectedVersionId)) {
                        continue;
                    }
                    if (removeVersion == null
                            || candidate.getTimestamp() < removeVersion.getTimestamp()
                            || (candidate.getTimestamp() == removeVersion.getTimestamp()
                                && (entry.getKey().compareTo(removeJob) < 0
                                    || (entry.getKey().equals(removeJob)
                                        && candidate.getRevision() < removeVersion.getRevision())))) {
                        removeJob = entry.getKey();
                        removeVersion = candidate;
                    }
                }
            }
            if (removeVersion == null) {
                break;
            }
            history.get(removeJob).remove(removeVersion);
            if (history.get(removeJob).isEmpty()) {
                history.remove(removeJob);
            }
            modified = true;
        }
        return modified;
    }

    static final class ActionSnapshot {
        final Map<String, PendingChange> changes;
        final Map<String, List<ScriptVersion>> history;
        final int maxVersions;
        final long maxTotalChars;
        final int retentionDays;
        final List<DriftAlert> driftAlerts;
        final int driftInterval;
        final long lastDriftCheck;

        ActionSnapshot(Map<String, PendingChange> changes, Map<String, List<ScriptVersion>> history,
                       int maxVersions, long maxTotalChars, int retentionDays,
                       List<DriftAlert> driftAlerts, int driftInterval, long lastDriftCheck) {
            this.changes = changes;
            this.history = history;
            this.maxVersions = maxVersions;
            this.maxTotalChars = maxTotalChars;
            this.retentionDays = retentionDays;
            this.driftAlerts = driftAlerts;
            this.driftInterval = driftInterval;
            this.lastDriftCheck = lastDriftCheck;
        }
    }

    synchronized ActionSnapshot captureState() {
        Map<String, PendingChange> changesCopy = new LinkedHashMap<>();
        for (Map.Entry<String, PendingChange> e : changes.entrySet()) {
            changesCopy.put(e.getKey(), copyChange(e.getValue()));
        }
        Map<String, List<ScriptVersion>> historyCopy = new LinkedHashMap<>();
        for (Map.Entry<String, List<ScriptVersion>> e : history.entrySet()) {
            List<ScriptVersion> list = new ArrayList<>();
            for (ScriptVersion v : e.getValue()) {
                list.add(copyVersion(v));
            }
            historyCopy.put(e.getKey(), list);
        }
        List<DriftAlert> alertsCopy = new ArrayList<>();
        for (DriftAlert alert : driftAlerts) {
            alertsCopy.add(copyAlert(alert));
        }
        return new ActionSnapshot(changesCopy, historyCopy,
                historyMaxVersionsPerJob, historyMaxTotalChars, historyRetentionDays,
                alertsCopy, driftCheckIntervalMinutes, lastDriftCheckAt);
    }

    synchronized void restoreState(ActionSnapshot snap) {
        changes = new LinkedHashMap<>();
        for (Map.Entry<String, PendingChange> e : snap.changes.entrySet()) {
            changes.put(e.getKey(), copyChange(e.getValue()));
        }
        history = new LinkedHashMap<>();
        for (Map.Entry<String, List<ScriptVersion>> e : snap.history.entrySet()) {
            List<ScriptVersion> list = new ArrayList<>();
            for (ScriptVersion v : e.getValue()) {
                list.add(copyVersion(v));
            }
            history.put(e.getKey(), list);
        }
        historyMaxVersionsPerJob = snap.maxVersions;
        historyMaxTotalChars = snap.maxTotalChars;
        historyRetentionDays = snap.retentionDays;
        driftAlerts = new ArrayList<>();
        for (DriftAlert alert : snap.driftAlerts) {
            driftAlerts.add(copyAlert(alert));
        }
        driftCheckIntervalMinutes = snap.driftInterval;
        lastDriftCheckAt = snap.lastDriftCheck;
    }

    private static DriftAlert copyAlert(DriftAlert a) {
        if (a == null) {
            return null;
        }
        DriftAlert x = new DriftAlert();
        x.setId(a.getId());
        x.setJobFullName(a.getJobFullName());
        x.setExpectedHash(a.getExpectedHash());
        x.setActualHash(a.getActualHash());
        x.setDetectedAt(a.getDetectedAt());
        x.setAcknowledgedAt(a.getAcknowledgedAt());
        x.setAcknowledgedBy(a.getAcknowledgedBy());
        return x;
    }

    private static PendingChange copyChange(PendingChange c) {
        if (c == null) {
            return null;
        }
        PendingChange x = new PendingChange();
        x.setId(c.getId());
        x.setJobFullName(c.getJobFullName());
        x.setLocalPath(c.getLocalPath());
        x.setBaseHash(c.getBaseHash());
        x.setProposedHash(c.getProposedHash());
        x.setOldScript(c.getOldScript());
        x.setProposedScript(c.getProposedScript());
        x.setStatus(c.getStatus());
        x.setReportedAt(c.getReportedAt());
        x.setUpdatedAt(c.getUpdatedAt());
        x.setReportedBy(c.getReportedBy());
        x.setNote(c.getNote());
        x.setBranch(c.getBranch());
        x.setCommitSha(c.getCommitSha());
        x.setPullRequestUrl(c.getPullRequestUrl());
        return x;
    }

    private static ScriptVersion copyVersion(ScriptVersion v) {
        if (v == null) {
            return null;
        }
        ScriptVersion x = new ScriptVersion();
        x.setId(v.getId());
        x.setJobFullName(v.getJobFullName());
        x.setRevision(v.getRevision());
        x.setScript(v.getScript());
        x.setScriptHash(v.getScriptHash());
        x.setTimestamp(v.getTimestamp());
        x.setActor(v.getActor());
        x.setSource(v.getSource());
        x.setValidationSkipped(v.isValidationSkipped());
        x.setRollbackOfVersionId(v.getRollbackOfVersionId());
        return x;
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

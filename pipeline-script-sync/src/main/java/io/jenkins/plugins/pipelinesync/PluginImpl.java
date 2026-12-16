package io.jenkins.plugins.pipelinesync;

import hudson.Plugin;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

    public PluginImpl() {
    }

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

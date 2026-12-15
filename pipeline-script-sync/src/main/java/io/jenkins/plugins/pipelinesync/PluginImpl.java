package io.jenkins.plugins.pipelinesync;

import hudson.Plugin;
import hudson.PluginWrapper;
import java.io.IOException;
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
    public void load() throws IOException {
        super.load();
        if (changes == null) {
            changes = new LinkedHashMap<>();
        }
    }

    public Map<String, PendingChange> getChanges() {
        return changes;
    }

    public synchronized PendingChange get(String id) {
        return changes.get(id);
    }

    public synchronized void put(PendingChange change) {
        changes.put(change.getId(), change);
        saveQuietly();
    }

    public synchronized List<PendingChange> list() {
        List<PendingChange> result = new ArrayList<>(changes.values());
        result.sort(Comparator.comparingLong(PendingChange::getReportedAt).reversed());
        return Collections.unmodifiableList(result);
    }

    public synchronized List<PendingChange> listForJob(String jobFullName) {
        List<PendingChange> result = new ArrayList<>();
        for (PendingChange c : changes.values()) {
            if (c.getJobFullName().equals(jobFullName)) {
                result.add(c);
            }
        }
        result.sort(Comparator.comparingLong(PendingChange::getReportedAt).reversed());
        return result;
    }

    public synchronized int pendingCount() {
        int count = 0;
        for (PendingChange c : changes.values()) {
            if (c.getStatus() == ChangeStatus.PENDING || c.getStatus() == ChangeStatus.STALE) {
                count++;
            }
        }
        return count;
    }

    public synchronized boolean hasActionable() {
        return pendingCount() > 0;
    }

    public synchronized void pruneOldEntries(long maxAgeMs) {
        long cutoff = System.currentTimeMillis() - maxAgeMs;
        boolean modified = false;
        Iterator<PendingChange> it = changes.values().iterator();
        while (it.hasNext()) {
            PendingChange c = it.next();
            boolean terminal = c.getStatus() == ChangeStatus.APPLIED || c.getStatus() == ChangeStatus.DISMISSED;
            if (terminal && c.getUpdatedAt() < cutoff) {
                it.remove();
                modified = true;
            }
        }
        if (modified) {
            saveQuietly();
        }
    }

    public synchronized void remove(String id) {
        if (changes.remove(id) != null) {
            saveQuietly();
        }
    }

    public synchronized void saveQuietly() {
        try {
            save();
        } catch (IOException e) {
            LOGGER.warning("Failed to save pipeline-script-sync state: " + e.getMessage());
        }
    }

    /** @return total number of tracked changes. */
    public synchronized int size() {
        return changes.size();
    }

    public static PluginImpl get() {
        return (PluginImpl) jenkins.model.Jenkins.get().getPlugin("pipeline-script-sync");
    }
}

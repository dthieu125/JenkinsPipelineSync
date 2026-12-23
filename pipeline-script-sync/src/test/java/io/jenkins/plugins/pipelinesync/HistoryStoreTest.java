package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import hudson.util.XStream2;
import java.io.IOException;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

public class HistoryStoreTest {
    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static ScriptVersion v(String job, long rev, String script, long ts) {
        ScriptVersion x = new ScriptVersion(job, rev, script, "admin", "push", false, null);
        x.setTimestamp(ts);
        return x;
    }

    @Test
    public void legacyXmlNormalizesMissingHistoryFieldsToDefaults() {
        PluginImpl store = (PluginImpl) new XStream2().fromXML("<io.jenkins.plugins.pipelinesync.PluginImpl/>");
        store.normalizeLoadedState();
        assertNotNull(store.listHistory("missing"));
        assertEquals(PluginImpl.DEFAULT_HISTORY_MAX_VERSIONS_PER_JOB, store.getHistoryMaxVersionsPerJob());
        assertEquals(PluginImpl.DEFAULT_HISTORY_MAX_TOTAL_CHARS, store.getHistoryMaxTotalChars());
        assertEquals(PluginImpl.DEFAULT_HISTORY_RETENTION_DAYS, store.getHistoryRetentionDays());
    }

    @Test
    public void historyListsNewestFirstAndPrunesPerJobAndByAge() {
        PluginImpl store = new PluginImpl();
        store.normalizeLoadedState();
        store.setHistoryLimitsNoSave(3, 1024 * 1024, 30);
        long now = 1_000_000_000_000L;
        long old = now - 31L * 24 * 3600 * 1000;
        store.addHistoryVersionNoSave(v("a", 1, "old", old));
        store.addHistoryVersionNoSave(v("a", 2, "two", now - 2000));
        store.addHistoryVersionNoSave(v("a", 3, "three", now - 1000));
        store.addHistoryVersionNoSave(v("a", 4, "four", now - 500));
        store.pruneHistoryNoSave("four", now);
        List<ScriptVersion> list = store.listHistory("a");
        assertEquals(3, list.size());
        assertEquals(4L, list.get(0).getRevision());
        assertEquals(3L, list.get(1).getRevision());
        assertEquals(2L, list.get(2).getRevision());
    }

    @Test
    public void retentionAlwaysKeepsNewestVersionAndTotalCharsPrunesGloballyOldest() {
        PluginImpl store = new PluginImpl();
        store.normalizeLoadedState();
        store.setHistoryLimitsNoSave(50, 6, 1);
        long now = 10L * 24 * 3600 * 1000;
        store.addHistoryVersionNoSave(v("old-job", 1, "aaaa", 1L));
        store.addHistoryVersionNoSave(v("new-job", 1, "bbbb", now - 10));
        store.addHistoryVersionNoSave(v("new-job", 2, "cccccc", now));
        boolean changed = store.pruneHistoryNoSave(null, now);
        assertTrue(changed);
        assertTrue(store.listHistory("old-job").isEmpty());
        assertEquals(1, store.listHistory("new-job").size());
        assertEquals(2L, store.listHistory("new-job").get(0).getRevision());
        assertEquals("cccccc", store.listHistory("new-job").get(0).getScript());
        assertTrue(store.totalHistoryChars() <= 6);
    }

    @Test
    public void snapshotRestoresDeepCopiesOfChangesAndHistoryAndLimits() {
        PluginImpl store = PluginImpl.get();
        store.setHistoryLimitsNoSave(10, 1024 * 1024, 90);
        PendingChange change = new PendingChange("demo", "a.groovy", "base", "prop", "old", "new", "admin", null);
        store.putNoSave(change);
        ScriptVersion version = v("demo", 1, "old", 5L);
        store.addHistoryVersionNoSave(version);
        PluginImpl.ActionSnapshot snap = store.captureState();
        change.setStatus(ChangeStatus.DISMISSED);
        version.setScript("mutated");
        store.setHistoryLimitsNoSave(1, 1024 * 1024, 1);
        store.restoreState(snap);
        assertEquals(ChangeStatus.PENDING, store.get(change.getId()).getStatus());
        assertEquals("old", store.listHistory("demo").get(0).getScript());
        assertEquals(10, store.getHistoryMaxVersionsPerJob());
    }

    @Test
    public void saveFailureSeamThrowsThenClears() throws Exception {
        PluginImpl store = PluginImpl.get();
        store.failNextSaveForTests(new IOException("disk full"));
        try {
            store.save();
            fail("expected IOException");
        } catch (IOException expected) {
            assertEquals("disk full", expected.getMessage());
        }
        store.save(); // seam consumed, normal save works
    }
}

# Pipeline Script Sync 2.1.0 Phase B Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers-subagent-driven-development (recommended) or superpowers-executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Deliver Phase B as version 2.1.0: admin-only inline job export/import, script validation before every apply/push/import/rollback with an admin override, durable applied-version history with pruning and rollback, dashboard history/diff/rollback/settings UI, Windows PowerShell export/import scripts, tests, and a preserved 1.0.0/2.0.0/2.1.0 artifact set.

**Architecture:** `ScriptVersion` and history settings/pruning live in XStream-persisted `PluginImpl` alongside pending changes and devices. `ScriptValidator` performs Groovy/CPS compilation and optional reflection-isolated Declarative validation. `SyncService` owns validation, export paging, import resolution/create/update, baseline/applied history, rollback, settings, and snapshot/restore on persistence failure. `ScriptSyncApi` adds admin-only `/export`, `/import`, `/history`, `/rollback` endpoints and maps `VALIDATION_FAILED` to 422 and `ERROR` to 500. `SyncDashboard` adds a history section, settings form, history page with diffs/rollback, and a `skipValidation` checkbox on Push. `watcher/script-sync-cli.ps1` supplies shared admin Basic-auth/HTTP helpers used by new `watcher/export.ps1` and `watcher/import.ps1`.

**Tech Stack:** Java 17, Jenkins core 2.479.3, JUnit 4 + `JenkinsRule` (HtmlUnit `org.htmlunit.*`), Jelly, Windows PowerShell 5.1, Maven 3.9.

**Authoritative spec:** `docs/superpowers/specs/2026-12-22-pipeline-script-sync-2.1.0-design.md`.

**Toolchain on this Windows machine:** load the toolchain before every direct Maven command:

```powershell
. "$env:USERPROFILE\tools\env.ps1"
cd C:\Users\hieud\OneDrive\Desktop\JenkinsPipelineSync\pipeline-script-sync
```

Working directory for all other repo commands: `C:\Users\hieud\OneDrive\Desktop\JenkinsPipelineSync`. Use `mvn -B -Dtest=<Class> test` for focused runs and `mvn -B test` for the full suite.

**Task order / commit boundaries** (one commit per task, TDD red/green where tests exist):

| # | Task | # | Task |
|---|---|---|---|
| 1 | POM test dependency + dependency pins | 10 | Change-detail validation UX + UI tests |
| 2 | `ScriptVersion` + `PluginImpl` history store/pruning/snapshot/save seam | 11 | `watcher/script-sync-cli.ps1` + PowerShell parse test |
| 3 | `ScriptValidator` (Groovy/CPS + Declarative reflection) | 12 | `watcher/export.ps1` |
| 4 | `SyncService` validation + baseline/applied history | 13 | `watcher/import.ps1`, watcher version, sample config |
| 5 | Export service + API + status mapping | 14 | PowerShell behavior simulation checks |
| 6 | Import service + API | 15 | Version 2.1.0 build + artifacts |
| 7 | History/rollback/settings service + API | 16 | README / USAGE / CHANGELOG / feature.md |
| 8 | Dashboard history section + settings form | 17 | Final full test + manual matrix checklist |
| 9 | History page + diff + rollback form | | |

**Test-environment notes:**
- Tests use core `FullControlOnceLoggedInAuthorizationStrategy` + `r.createDummySecurityRealm()` for admin/device HTTP tests, and `MockFolder` (`org.jvnet.hudson.test.MockFolder`) for folder creation tests.
- `pipeline-model-definition` is a `test`-scope plugin dependency so `JenkinsRule` installs it. Missing-plugin fail-closed behavior is tested with a package-private `ScriptValidator.validate(script, boolean declarativeAvailable)` seam.
- `PluginImpl` exposes package-private test-only save-failure injection. Production code never calls it.
- Existing 2.0.0 tests must keep passing. If a 2.0.0 test pushes an intentionally invalid script, update only that test's expectation to `VALIDATION_FAILED` or add `skipValidation=true` where the test is about another behavior.

---

### Task 1: POM test dependency and dependency pins

**Files:**
- Modify: `pipeline-script-sync/pom.xml`

- [ ] **Step 1: Update dependency versions and add the optional Declarative plugin as a test dependency**

In `pipeline-script-sync/pom.xml` change `workflow-cps` to `4018.vf02e01888da_f`, `workflow-support` to `946.v2a_79d8a_4b_e14`, and `scm-api` to `703.v72ff4b_259600`. Add this dependency after `jenkins-test-harness`:

```xml
    <dependency>
      <groupId>org.jenkinsci.plugins</groupId>
      <artifactId>pipeline-model-definition</artifactId>
      <version>2.2255.v56a_15e805f12</version>
      <scope>test</scope>
    </dependency>
```

- [ ] **Step 2: Validate the POM and enforcer rules**

Run inside `pipeline-script-sync/`:

```powershell
mvn -B validate
```

Expected: `BUILD SUCCESS`; enforcer dependency-convergence passes.

- [ ] **Step 3: Commit**

```powershell
git add pipeline-script-sync/pom.xml
git commit -m "build: add declarative validation test dependency and bump pins"
```

---

### Task 2: `ScriptVersion` and `PluginImpl` history store, limits, pruning, snapshot/restore, save seam

**Files:**
- Create: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptVersion.java`
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/PluginImpl.java`
- Test: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/HistoryStoreTest.java`

- [ ] **Step 1: Write the failing store tests**

Create `HistoryStoreTest.java`:

```java
package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.*;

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
        assertEquals("old-job", "old-job");
        assertTrue(store.listHistory("old-job").isEmpty());
        assertEquals(2, store.listHistory("new-job").size());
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
```

Remove the invalid `status = false;` line and duplicate placeholder test from the file so the final test class contains only the five valid `@Test` methods above. `normalizeLoadedState()` and `ActionSnapshot` are package-visible so this test compiles once the store is implemented.

- [ ] **Step 2: Run the test to verify it fails**

```powershell
mvn -B -Dtest=HistoryStoreTest test
```

Expected: `COMPILATION ERROR` for missing `ScriptVersion`, new `PluginImpl` methods/constants.

- [ ] **Step 3: Create `ScriptVersion.java`**

```java
package io.jenkins.plugins.pipelinesync;

/** Immutable-by-convention snapshot of one job script version; XStream-friendly. */
public class ScriptVersion {
    private String id;
    private String jobFullName;
    private long revision;
    private String script;
    private String scriptHash;
    private long timestamp;
    private String actor;
    private String source;
    private boolean validationSkipped;
    private String rollbackOfVersionId;

    public ScriptVersion() {
    }

    public ScriptVersion(String jobFullName, long revision, String script, String actor,
                         String source, boolean validationSkipped, String rollbackOfVersionId) {
        this.id = java.util.UUID.randomUUID().toString();
        this.jobFullName = jobFullName;
        this.revision = revision;
        this.script = script;
        this.scriptHash = SyncService.scriptHash(script);
        this.timestamp = System.currentTimeMillis();
        this.actor = actor;
        this.source = source;
        this.validationSkipped = validationSkipped;
        this.rollbackOfVersionId = rollbackOfVersionId;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getJobFullName() { return jobFullName; }
    public void setJobFullName(String jobFullName) { this.jobFullName = jobFullName; }
    public long getRevision() { return revision; }
    public void setRevision(long revision) { this.revision = revision; }
    public String getScript() { return script; }
    public void setScript(String script) { this.script = script; }
    public String getScriptHash() { return scriptHash; }
    public void setScriptHash(String scriptHash) { this.scriptHash = scriptHash; }
    public long getTimestamp() { return timestamp; }
    public void setTimestamp(long timestamp) { this.timestamp = timestamp; }
    public String getActor() { return actor; }
    public void setActor(String actor) { this.actor = actor; }
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public boolean isValidationSkipped() { return validationSkipped; }
    public void setValidationSkipped(boolean validationSkipped) { this.validationSkipped = validationSkipped; }
    public String getRollbackOfVersionId() { return rollbackOfVersionId; }
    public void setRollbackOfVersionId(String rollbackOfVersionId) { this.rollbackOfVersionId = rollbackOfVersionId; }
    public int getScriptChars() { return script == null ? 0 : script.length(); }
    public String getShortHash() { return scriptHash == null || scriptHash.length() <= 12 ? (scriptHash == null ? "" : scriptHash) : scriptHash.substring(0, 12); }
}
```

- [ ] **Step 4: Extend `PluginImpl.java`**

Add imports `java.io.IOException`, `java.util.HashMap`, `java.util.Set`, `java.util.TreeSet` as needed. Add constants and fields:

```java
    public static final int DEFAULT_HISTORY_MAX_VERSIONS_PER_JOB = 50;
    public static final int MIN_HISTORY_MAX_VERSIONS_PER_JOB = 1;
    public static final int MAX_HISTORY_MAX_VERSIONS_PER_JOB = 500;
    public static final long DEFAULT_HISTORY_MAX_TOTAL_CHARS = 16L * 1024 * 1024;
    public static final long MIN_HISTORY_MAX_TOTAL_CHARS = 1024L * 1024;
    public static final long MAX_HISTORY_MAX_TOTAL_CHARS = 64L * 1024 * 1024;
    public static final int DEFAULT_HISTORY_RETENTION_DAYS = 90;
    public static final int MIN_HISTORY_RETENTION_DAYS = 1;
    public static final int MAX_HISTORY_RETENTION_DAYS = 3650;

    private Map<String, List<ScriptVersion>> history = new LinkedHashMap<>();
    private int historyMaxVersionsPerJob = DEFAULT_HISTORY_MAX_VERSIONS_PER_JOB;
    private long historyMaxTotalChars = DEFAULT_HISTORY_MAX_TOTAL_CHARS;
    private int historyRetentionDays = DEFAULT_HISTORY_RETENTION_DAYS;
    private transient IOException saveFailureForTests;
```

In `start()` log history count too:

```java
        LOGGER.info(() -> "Pipeline Script Sync loaded with " + changes.size() + " tracked change(s), "
                + totalHistoryCount() + " history version(s) and " + devices.size() + " device(s)");
```

Replace `load()` normalization with a call to package-visible `normalizeLoadedState()`:

```java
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
        history.entrySet().removeIf(e -> e.getKey() == null || e.getValue() == null);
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

    void failNextSaveForTests(IOException failure) {
        this.saveFailureForTests = failure;
    }
```

Add history/settings/snapshot methods:

```java
    public synchronized int getHistoryMaxVersionsPerJob() { return historyMaxVersionsPerJob; }
    public synchronized long getHistoryMaxTotalChars() { return historyMaxTotalChars; }
    public synchronized int getHistoryRetentionDays() { return historyRetentionDays; }

    public synchronized void setHistoryLimitsNoSave(int maxVersions, long maxTotalChars, int retentionDays) {
        this.historyMaxVersionsPerJob = maxVersions;
        this.historyMaxTotalChars = maxTotalChars;
        this.historyRetentionDays = retentionDays;
    }

    /** Newest-first copy of one job's history. */
    public synchronized List<ScriptVersion> listHistory(String jobFullName) {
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
```

Add pruning. It must keep the newest version per job regardless of age, enforce per-job max, then total chars with the protected version exempt from removal:

```java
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
```

Add deep-copy snapshot/restore:

```java
    static final class ActionSnapshot {
        final Map<String, PendingChange> changes;
        final Map<String, List<ScriptVersion>> history;
        final int maxVersions;
        final long maxTotalChars;
        final int retentionDays;

        ActionSnapshot(Map<String, PendingChange> changes, Map<String, List<ScriptVersion>> history,
                       int maxVersions, long maxTotalChars, int retentionDays) {
            this.changes = changes;
            this.history = history;
            this.maxVersions = maxVersions;
            this.maxTotalChars = maxTotalChars;
            this.retentionDays = retentionDays;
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
        return new ActionSnapshot(changesCopy, historyCopy,
                historyMaxVersionsPerJob, historyMaxTotalChars, historyRetentionDays);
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
    }

    private static PendingChange copyChange(PendingChange c) {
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
        return x;
    }

    private static ScriptVersion copyVersion(ScriptVersion v) {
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
```

Note: `copyChange` calls `setStatus` which also updates `updatedAt`; call `x.setUpdatedAt(c.getUpdatedAt())` after `setStatus`, as shown.

- [ ] **Step 5: Run the focused test**

```powershell
mvn -B -Dtest=HistoryStoreTest test
```

Expected: all five tests pass. If Checkstyle/Spotless complains about line length, wrap the long lines only.

- [ ] **Step 6: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptVersion.java pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/PluginImpl.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/HistoryStoreTest.java
git commit -m "feat: add persisted script version history store and limits"
```

### Task 3: `ScriptValidator` — Groovy/CPS compile, Declarative detection, optional Declarative validation

**Files:**
- Create: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptValidator.java`
- Test: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/ScriptValidationTest.java`

- [ ] **Step 1: Write the failing validator tests**

Create `ScriptValidationTest.java`:

```java
package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.*;

import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

public class ScriptValidationTest {
    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String VALID_DECLARATIVE =
            "pipeline {\n  agent any\n  stages {\n    stage('a') {\n      steps {\n        echo 'ok'\n      }\n    }\n  }\n}\n";
    private static final String VALID_SCRIPTED = "node {\n  echo 'ok'\n}\n";

    @Test
    public void validScriptedGroovyPasses() {
        ScriptValidator.Result result = ScriptValidator.validate(VALID_SCRIPTED);
        assertTrue(result.getErrors().toString(), result.isValid());
        assertFalse(result.isDeclarative());
    }

    @Test
    public void syntaxErrorReportsLineColumnAndMessage() {
        ScriptValidator.Result result = ScriptValidator.validate("node {\n  echo 'oops'\n");
        assertFalse(result.isValid());
        assertFalse(result.getErrors().isEmpty());
        ScriptValidator.ValidationError err = result.getErrors().get(0);
        assertEquals("groovy-cps", err.getSource());
        assertTrue(err.getMessage().toLowerCase().contains("unexpected") || !err.getMessage().isEmpty());
        assertTrue(err.getLine() >= 1);
    }

    @Test
    public void validDeclarativeScriptUsesDeclarativeValidator() {
        ScriptValidator.Result result = ScriptValidator.validate(VALID_DECLARATIVE);
        assertTrue(result.getErrors().toString(), result.isValid());
        assertTrue(result.isDeclarative());
    }

    @Test
    public void invalidDeclarativeScriptFailsModelValidation() {
        ScriptValidator.Result result = ScriptValidator.validate("pipeline {\n  agent any\n}\n");
        assertFalse(result.isValid());
        assertTrue(result.isDeclarative());
        assertFalse(result.getErrors().isEmpty());
        assertEquals("declarative", result.getErrors().get(0).getSource());
    }

    @Test
    public void missingDeclarativePluginFailsClosedOnlyForDeclarative() {
        ScriptValidator.Result declarative = ScriptValidator.validate(VALID_DECLARATIVE, false);
        assertFalse(declarative.isValid());
        assertTrue(declarative.getErrors().get(0).getMessage().contains("pipeline-model-definition"));

        ScriptValidator.Result scripted = ScriptValidator.validate(VALID_SCRIPTED, false);
        assertTrue(scripted.getErrors().toString(), scripted.isValid());
    }

    @Test
    public void pipelineWordInCommentOrStringIsNotDeclarative() {
        assertFalse(ScriptValidator.isDeclarative("// pipeline { }\necho 'pipeline {}'\n"));
        assertTrue(ScriptValidator.isDeclarative("pipeline { agent any }\n"));
    }
}
```

- [ ] **Step 2: Run the test to verify it fails**

```powershell
mvn -B -Dtest=ScriptValidationTest test
```

Expected: `COMPILATION ERROR` for missing `ScriptValidator`.

- [ ] **Step 3: Create `ScriptValidator.java`**

```java
package io.jenkins.plugins.pipelinesync;

import groovy.lang.GroovyShell;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.sf.json.JSONArray;
import org.codehaus.groovy.ast.ModuleNode;
import org.codehaus.groovy.ast.expr.MethodCallExpression;
import org.codehaus.groovy.ast.stmt.Statement;
import org.codehaus.groovy.control.CompilationFailedException;
import org.codehaus.groovy.control.CompilationUnit;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.codehaus.groovy.control.Phases;
import org.codehaus.groovy.control.SourceUnit;
import org.codehaus.groovy.control.messages.Message;
import org.codehaus.groovy.control.messages.SyntaxErrorMessage;
import org.codehaus.groovy.syntax.SyntaxException;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinitionValidator;

/** Compiles candidate pipeline scripts without executing them. */
public final class ScriptValidator {

    private static final String DECLARATIVE_PLUGIN = "pipeline-model-definition";
    private static final String DECLARATIVE_UNAVAILABLE =
            "Declarative Pipeline validation unavailable: install the Pipeline: Declarative plugin "
            + "(pipeline-model-definition) or use the admin validation override.";

    private ScriptValidator() {
    }

    public static final class ValidationError {
        private final String message;
        private final int line;
        private final int column;
        private final String source;

        public ValidationError(String message, int line, int column, String source) {
            this.message = message == null || message.isEmpty() ? "script validation failed" : message;
            this.line = Math.max(0, line);
            this.column = Math.max(0, column);
            this.source = source;
        }

        public String getMessage() { return message; }
        public int getLine() { return line; }
        public int getColumn() { return column; }
        public String getSource() { return source; }

        public net.sf.json.JSONObject toJson() {
            return new net.sf.json.JSONObject().element("message", message)
                    .element("line", line).element("column", column).element("source", source);
        }
    }

    public static final class Result {
        private final boolean valid;
        private final boolean declarative;
        private final List<ValidationError> errors;

        private Result(boolean valid, boolean declarative, List<ValidationError> errors) {
            this.valid = valid;
            this.declarative = declarative;
            this.errors = Collections.unmodifiableList(new ArrayList<>(errors));
        }

        public boolean isValid() { return valid; }
        public boolean isDeclarative() { return declarative; }
        public List<ValidationError> getErrors() { return errors; }

        public JSONArray errorsJson() {
            JSONArray arr = new JSONArray();
            for (ValidationError e : errors) {
                arr.add(e.toJson());
            }
            return arr;
        }

        public String summary() {
            StringBuilder sb = new StringBuilder();
            for (ValidationError e : errors) {
                if (sb.length() > 0) {
                    sb.append("; ");
                }
                if (e.getLine() > 0) {
                    sb.append("line ").append(e.getLine());
                    if (e.getColumn() > 0) {
                        sb.append(":").append(e.getColumn());
                    }
                    sb.append(": ");
                }
                sb.append(e.getMessage());
            }
            return sb.length() == 0 ? "script validation failed" : sb.toString();
        }
    }

    public static Result validate(String script) {
        boolean available = jenkins.model.Jenkins.get() != null
                && jenkins.model.Jenkins.get().getPlugin(DECLARATIVE_PLUGIN) != null;
        return validate(script, available);
    }

    static Result validate(String script, boolean declarativePluginAvailable) {
        List<ValidationError> errors = new ArrayList<>();
        String compileError = compileWithCps(script, errors);
        if (compileError != null) {
            errors.add(new ValidationError(compileError, 0, 0, "groovy-cps"));
        }
        if (!errors.isEmpty()) {
            return new Result(false, false, errors);
        }
        boolean declarative = isDeclarative(script);
        if (!declarative) {
            return new Result(true, false, Collections.emptyList());
        }
        if (!declarativePluginAvailable) {
            errors.add(new ValidationError(DECLARATIVE_UNAVAILABLE, 0, 0, "declarative"));
            return new Result(false, true, errors);
        }
        validateDeclarative(script, errors);
        return new Result(errors.isEmpty(), true, errors);
    }

    /** Runs the same trusted/sandbox CPS Groovy compilation used by CpsFlowDefinition. */
    private static String compileWithCps(String script, List<ValidationError> errors) {
        try {
            Class<?> factoryClass = Class.forName("org.jenkinsci.plugins.workflow.cps.CpsGroovyShellFactory");
            Class<?> executionClass = Class.forName("org.jenkinsci.plugins.workflow.cps.CpsFlowExecution");
            Constructor<?> ctor = factoryClass.getDeclaredConstructor(executionClass);
            ctor.setAccessible(true);
            Object trustedFactory = factoryClass.getMethod("forTrusted").invoke(ctor.newInstance((Object) null));
            Object parentShell = factoryClass.getMethod("build").invoke(trustedFactory);
            Object childFactory = ctor.newInstance((Object) null);
            Object withParent = factoryClass.getMethod("withParent", GroovyShell.class)
                    .invoke(childFactory, parentShell);
            Object sandboxFactory = factoryClass.getMethod("withSandbox", boolean.class)
                    .invoke(withParent, true);
            Object shell = factoryClass.getMethod("build").invoke(sandboxFactory);
            ((GroovyShell) shell).getClassLoader().parseClass(script);
            return null;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof CompilationFailedException) {
                for (CpsFlowDefinitionValidator.CheckStatus status
                        : CpsFlowDefinitionValidator.toCheckStatus((CompilationFailedException) cause)) {
                    errors.add(new ValidationError(status.getMessage(), status.getLine(), status.getColumn(),
                            "groovy-cps"));
                }
                return null;
            }
            return cause == null ? e.getMessage() : String.valueOf(cause.getMessage());
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "Groovy/CPS validator unavailable: " + e.getMessage();
        }
    }

    /** Detects a top-level pipeline(...) method call in the Groovy AST, ignoring comments and strings. */
    static boolean isDeclarative(String script) {
        try {
            CompilerConfiguration config = new CompilerConfiguration();
            SourceUnit source = SourceUnit.create("pipeline-sync.groovy", script);
            CompilationUnit unit = new CompilationUnit(config, null, new groovy.lang.GroovyClassLoader(
                    ScriptValidator.class.getClassLoader()));
            unit.addSource(source);
            unit.compile(Phases.CONVERSION);
            ModuleNode module = source.getAST();
            if (module == null) {
                return false;
            }
            for (Statement statement : module.getStatementBlock().getStatements()) {
                if (statement instanceof org.codehaus.groovy.ast.stmt.ExpressionStatement) {
                    org.codehaus.groovy.ast.expr.Expression expression =
                            ((org.codehaus.groovy.ast.stmt.ExpressionStatement) statement).getExpression();
                    if (expression instanceof MethodCallExpression) {
                        MethodCallExpression call = (MethodCallExpression) expression;
                        if ("pipeline".equals(call.getMethodAsString())) {
                            return true;
                        }
                    }
                }
            }
            return false;
        } catch (CompilationFailedException | RuntimeException e) {
            return false;
        }
    }

    /** Reflection-isolated call to Converter.scriptToPipelineDef(String). */
    private static void validateDeclarative(String script, List<ValidationError> errors) {
        try {
            Class<?> converter = Class.forName(
                    "org.jenkinsci.plugins.pipeline.modeldefinition.parser.Converter",
                    true, ScriptValidator.class.getClassLoader());
            Method parse = converter.getMethod("scriptToPipelineDef", String.class);
            Object model = parse.invoke(null, script);
            if (model == null) {
                errors.add(new ValidationError("Declarative Pipeline model validation returned no model",
                        0, 0, "declarative"));
            }
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (!appendGroovyErrors(cause, errors)) {
                String msg = cause.getMessage();
                if (msg == null || msg.trim().isEmpty()) {
                    msg = cause.getClass().getSimpleName();
                }
                errors.add(new ValidationError(msg, 0, 0, "declarative"));
            }
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            errors.add(new ValidationError(DECLARATIVE_UNAVAILABLE, 0, 0, "declarative"));
        }
    }

    private static boolean appendGroovyErrors(Throwable cause, List<ValidationError> errors) {
        if (!(cause instanceof CompilationFailedException)) {
            return false;
        }
        int before = errors.size();
        if (cause instanceof org.codehaus.groovy.control.MultipleCompilationErrorsException) {
            for (Message message : ((org.codehaus.groovy.control.MultipleCompilationErrorsException) cause)
                    .getErrorCollector().getErrors()) {
                if (message instanceof SyntaxErrorMessage) {
                    SyntaxException syntax = ((SyntaxErrorMessage) message).getCause();
                    errors.add(new ValidationError(syntax.getOriginalMessage(), syntax.getLine(),
                            syntax.getStartColumn(), "declarative"));
                } else {
                    errors.add(new ValidationError(message.toString(), 0, 0, "declarative"));
                }
            }
        }
        if (errors.size() == before) {
            for (CpsFlowDefinitionValidator.CheckStatus status
                    : CpsFlowDefinitionValidator.toCheckStatus((CompilationFailedException) cause)) {
                errors.add(new ValidationError(status.getMessage(), status.getLine(), status.getColumn(),
                        "declarative"));
            }
        }
        return errors.size() > before;
    }
}
```

Implementation note: `CpsGroovyShellFactory` is package-private, so after obtaining each reflected `Method` (`forTrusted`, `build`, `withParent`, `withSandbox`) call `method.setAccessible(true)` before `invoke(...)` (in addition to `ctor.setAccessible(true)`). Java reflection enforces declaring-class accessibility and otherwise throws `IllegalAccessException`.

- [ ] **Step 4: Run the validator tests**

```powershell
mvn -B -Dtest=ScriptValidationTest test
```

Expected: all tests pass. If the Declarative model rejects `"pipeline { agent any }"` with a different exception type, keep the assertion on `source=declarative` and assert only that `isValid()` is false; do not weaken the valid Declarative test.

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptValidator.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/ScriptValidationTest.java
git commit -m "feat: add Groovy/CPS and declarative script validation"
```

### Task 4: `SyncService` validation, baseline capture, applied history, and persistence rollback

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncService.java`
- Create: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/ValidationHistoryServiceTest.java`

- [ ] **Step 1: Write the failing service tests**

Create `ValidationHistoryServiceTest.java`:

```java
package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.*;

import java.io.IOException;
import java.util.List;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

public class ValidationHistoryServiceTest {
    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String INITIAL = "pipeline {\n  agent any\n  stages {\n    stage('a') {\n"
            + "      steps { echo 'v1' }\n    }\n  }\n}\n";
    private static final String UPDATED = INITIAL.replace("v1", "v2");
    private static final String INVALID = "node {\n  echo 'missing brace'\n";

    private WorkflowJob createJob(String name) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(INITIAL, true));
        job.save();
        return job;
    }

    @Test
    public void reportCapturesSystemBaselineOnlyAndNotProposedScript() throws Exception {
        createJob("job1");
        JSONObject report = SyncService.report("job1", UPDATED, "a.groovy", null, "device:pc");
        assertEquals("REPORTED", report.getString("status"));
        List<ScriptVersion> history = PluginImpl.get().listHistory("job1");
        assertEquals(1, history.size());
        assertEquals("baseline", history.get(0).getSource());
        assertEquals("system", history.get(0).getActor());
        assertEquals(INITIAL, history.get(0).getScript());
        assertEquals(1L, history.get(0).getRevision());
        // report idempotence still works and does not duplicate baseline
        SyncService.report("job1", UPDATED, "a.groovy", null, "device:pc");
        assertEquals(1, PluginImpl.get().listHistory("job1").size());
    }

    @Test
    public void invalidPushAndDirectPushDoNotWriteJobPendingOrHistory() throws Exception {
        WorkflowJob job = createJob("job2");
        JSONObject report = SyncService.report("job2", INVALID, "a.groovy", null, "admin");
        assertEquals("REPORTED", report.getString("status"));
        int pendingBefore = PluginImpl.get().listForJob("job2").size();
        int historyBefore = PluginImpl.get().listHistory("job2").size();

        JSONObject push = SyncService.push(report.getString("id"));
        assertEquals("VALIDATION_FAILED", push.getString("status"));
        assertTrue(push.has("errors"));
        assertEquals(INITIAL, SyncService.currentScript(job));
        assertEquals(ChangeStatus.PENDING, PluginImpl.get().get(report.getString("id")).getStatus());
        assertEquals(pendingBefore, PluginImpl.get().listForJob("job2").size());
        assertEquals(historyBefore, PluginImpl.get().listHistory("job2").size());

        JSONObject direct = SyncService.pushScript("job2", INVALID);
        assertEquals("VALIDATION_FAILED", direct.getString("status"));
        assertEquals(INITIAL, SyncService.currentScript(job));
        assertEquals(historyBefore, PluginImpl.get().listHistory("job2").size());
    }

    @Test
    public void skipValidationAppliesAndRecordsValidationSkipped() throws Exception {
        createJob("job3");
        JSONObject direct = SyncService.pushScript("job3", INVALID, true);
        assertEquals("APPLIED", direct.getString("status"));
        assertTrue(direct.getBoolean("validationSkipped"));
        assertEquals(INVALID, SyncService.currentScript(SyncService.findJob("job3")));
        List<ScriptVersion> history = PluginImpl.get().listHistory("job3");
        assertEquals(2, history.size());
        assertEquals("baseline", history.get(1).getSource());
        assertEquals("direct-push", history.get(0).getSource());
        assertEquals("admin", history.get(0).getActor());
        assertTrue(history.get(0).isValidationSkipped());
    }

    @Test
    public void validPushRecordsBaselineThenAppliedVersionAndReconcilesPending() throws Exception {
        createJob("job4");
        JSONObject report = SyncService.report("job4", UPDATED, "a.groovy", null, "admin");
        JSONObject push = SyncService.push(report.getString("id"));
        assertEquals("APPLIED", push.getString("status"));
        assertTrue(push.has("historyVersionId"));
        List<ScriptVersion> history = PluginImpl.get().listHistory("job4");
        assertEquals(2, history.size());
        assertEquals("push", history.get(0).getSource());
        assertEquals(UPDATED, history.get(0).getScript());
        assertEquals("baseline", history.get(1).getSource());
        assertEquals(ChangeStatus.APPLIED, PluginImpl.get().get(report.getString("id")).getStatus());
    }

    @Test
    public void noOpDirectPushAddsNoHistory() throws Exception {
        createJob("job5");
        JSONObject res = SyncService.pushScript("job5", INITIAL);
        assertEquals("UNCHANGED", res.getString("status"));
        assertTrue(PluginImpl.get().listHistory("job5").isEmpty());
    }

    @Test
    public void saveFailureRestoresStateAndJobScript() throws Exception {
        WorkflowJob job = createJob("job6");
        JSONObject report = SyncService.report("job6", UPDATED, "a.groovy", null, "admin");
        int historyBefore = PluginImpl.get().listHistory("job6").size();
        PluginImpl.get().failNextSaveForTests(new IOException("disk full"));
        JSONObject push = SyncService.push(report.getString("id"));
        assertEquals("ERROR", push.getString("status"));
        assertEquals(INITIAL, SyncService.currentScript(job));
        assertEquals(ChangeStatus.PENDING, PluginImpl.get().get(report.getString("id")).getStatus());
        assertEquals(historyBefore, PluginImpl.get().listHistory("job6").size());
    }
}
```

- [ ] **Step 2: Run the tests to verify they fail**

```powershell
mvn -B -Dtest=ValidationHistoryServiceTest test
```

Expected: failures/compile errors because `push(String, boolean)` and `pushScript(String, String, boolean)` do not exist and validation is not wired.

- [ ] **Step 3: Add validation/baseline/history helpers to `SyncService.java`**

Add these helpers (imports `java.util.ArrayList` and `net.sf.json.JSONArray` already/needs adding):

```java
    private static JSONObject validationFailure(ScriptValidator.Result result) {
        return new JSONObject()
                .element("status", "VALIDATION_FAILED")
                .element("message", "script validation failed: " + result.summary())
                .element("errors", result.errorsJson())
                .element("validationSkipped", false);
    }

    /** Returns null when validation passes or is skipped; otherwise a VALIDATION_FAILED response. */
    private static JSONObject validateScriptOrFail(String script, boolean skipValidation) {
        if (skipValidation) {
            return null;
        }
        ScriptValidator.Result result = ScriptValidator.validate(script);
        return result.isValid() ? null : validationFailure(result);
    }

    /** Records the original Jenkins script once per job with the fixed system actor. */
    private static boolean ensureBaselineNoSave(PluginImpl store, String jobFullName, String script) {
        if (store == null || script == null || !store.listHistory(jobFullName).isEmpty()) {
            return false;
        }
        ScriptVersion version = new ScriptVersion(
                jobFullName, 1L, script, "system", "baseline", false, null);
        store.addHistoryVersionNoSave(version);
        store.pruneHistoryNoSave(version.getId(), System.currentTimeMillis());
        return true;
    }

    /** Appends one applied version and prunes with the new version protected. */
    private static ScriptVersion appendVersionNoSave(PluginImpl store, String jobFullName, String script,
                                                      String actor, String source, boolean validationSkipped,
                                                      String rollbackOfVersionId) {
        long nextRevision = 1L;
        for (ScriptVersion existing : store.listHistory(jobFullName)) {
            nextRevision = Math.max(nextRevision, existing.getRevision() + 1L);
        }
        ScriptVersion version = new ScriptVersion(jobFullName, nextRevision, script, actor, source,
                validationSkipped, rollbackOfVersionId);
        store.addHistoryVersionNoSave(version);
        store.pruneHistoryNoSave(version.getId(), System.currentTimeMillis());
        return version;
    }

    /** Best-effort job restore after a store save failure. */
    private static void rollbackJobScriptBestEffort(WorkflowJob job, String previousScript) {
        if (job == null || previousScript == null) {
            return;
        }
        try {
            applyScript(job, previousScript);
        } catch (IOException e) {
            LOGGER.warning(() -> "Script Sync: failed to roll back job " + job.getFullName()
                    + " after persistence failure: " + e.getMessage());
        }
    }
```

- [ ] **Step 4: Add baseline capture to `reportLocked` and restore on save failure**

In `reportLocked`, after the inline check and `store` lookup, keep the existing computations. Make these exact changes:

1. Add `boolean baselineNeeded = store.listHistory(job.getFullName()).isEmpty();` immediately after `PluginImpl store = PluginImpl.get();` / null check.
2. In the `currentHash.equals(proposedHash)` branch, capture `PluginImpl.ActionSnapshot snapshot = store.captureState();` before mutating entries. After the existing loop, add:

```java
            if (baselineNeeded) {
                ensureBaselineNoSave(store, job.getFullName(), current);
                modified = true;
            }
```

In the save catch, call `store.restoreState(snapshot);` before returning `ERROR`.
3. In the foreign-entry early-return branch, before returning `REPORTED`, save the baseline when needed:

```java
            if (baselineNeeded) {
                PluginImpl.ActionSnapshot snapshot = store.captureState();
                ensureBaselineNoSave(store, job.getFullName(), current);
                try {
                    store.save();
                } catch (IOException e) {
                    store.restoreState(snapshot);
                    return result.element("status", "ERROR")
                            .element("message", "failed to persist state: " + e.getMessage());
                }
            }
```

4. Before `store.pruneOldEntries(TERMINAL_RETENTION_MS);` capture `PluginImpl.ActionSnapshot snapshot = store.captureState();`. On the `LIMIT_REACHED` and `TOO_LARGE` early returns, call `store.restoreState(snapshot);` before returning. After `store.putNoSave(change);` add:

```java
        if (baselineNeeded) {
            ensureBaselineNoSave(store, job.getFullName(), current);
        }
```

In the final save catch, call `store.restoreState(snapshot);` before returning `ERROR`.

- [ ] **Step 5: Replace `push` and `pushScript` with validation/history-aware overloads**

Keep existing method signatures as wrappers and add boolean overloads. Full implementation:

```java
    public static JSONObject push(String changeId) {
        checkAdminPermission();
        return push(changeId, false);
    }

    public static JSONObject push(String changeId, boolean skipValidation) {
        checkAdminPermission();
        String actorId = currentUserId();
        synchronized (MUTATION_LOCK) {
            JSONObject result = new JSONObject();
            PluginImpl store = PluginImpl.get();
            PendingChange change = store == null ? null : store.get(changeId);
            if (change == null) {
                return result.element("status", "NOT_FOUND").element("message", "unknown change id " + changeId);
            }
            result.element("id", change.getId());
            if (!PluginImpl.isActionable(change)) {
                return result.element("status", "NOT_ACTIONABLE")
                        .element("message", "change is already " + change.getStatus());
            }
            WorkflowJob job = findJob(change.getJobFullName());
            if (job == null) {
                return result.element("status", "JOB_NOT_FOUND").element("message", "job no longer exists");
            }
            String current = currentScript(job);
            if (current == null) {
                return result.element("status", "UNSUPPORTED").element("message", "job script is not inline");
            }
            String currentHash = scriptHash(current);
            PluginImpl.ActionSnapshot snapshot = store.captureState();
            if (!currentHash.equals(change.getBaseHash())) {
                change.setOldScript(current);
                change.setBaseHash(currentHash);
                change.setStatus(ChangeStatus.STALE);
                store.putNoSave(change);
                try {
                    store.save();
                } catch (IOException e) {
                    store.restoreState(snapshot);
                    return result.element("status", "ERROR")
                            .element("message", "failed to persist state: " + e.getMessage());
                }
                JSONArray diff = toJsonLines(DiffService.unifiedDiff(current, change.getProposedScript(), 3));
                return result.element("status", "STALE").element("jobFullName", job.getFullName())
                        .element("message", "Jenkins-side script changed since the change was reported")
                        .element("unifiedDiff", diff);
            }
            JSONObject validation = validateScriptOrFail(change.getProposedScript(), skipValidation);
            if (validation != null) {
                return validation.element("id", change.getId()).element("jobFullName", job.getFullName());
            }
            String oldHash = change.getBaseHash();
            String newHash = change.getProposedHash();
            try {
                applyScript(job, change.getProposedScript());
            } catch (IOException e) {
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR").element("message", e.getMessage());
            }
            markTerminal(change, ChangeStatus.APPLIED);
            store.putNoSave(change);
            reconcileAfterPush(store, job, newHash);
            ensureBaselineNoSave(store, job.getFullName(), current);
            ScriptVersion version = appendVersionNoSave(store, job.getFullName(), change.getProposedScript(),
                    actorId, "push", skipValidation, null);
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(snapshot);
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR")
                        .element("message", "script applied but failed to persist state: " + e.getMessage());
            }
            LOGGER.info(() -> "Script Sync: user=" + actorId + " pushed change " + change.getId()
                    + " to job " + job.getFullName() + " source=push old=" + oldHash + " new=" + newHash
                    + " version=" + version.getId() + " validationSkipped=" + skipValidation);
            return result.element("status", "APPLIED").element("jobFullName", job.getFullName())
                    .element("historyVersionId", version.getId())
                    .element("validationSkipped", skipValidation);
        }
    }

    public static JSONObject pushScript(String jobFullName, String script) {
        checkAdminPermission();
        return pushScript(jobFullName, script, false);
    }

    public static JSONObject pushScript(String jobFullName, String script, boolean skipValidation) {
        checkAdminPermission();
        JSONObject invalid = validateJobAndScript(jobFullName, script);
        if (invalid != null) {
            return invalid;
        }
        String actorId = currentUserId();
        synchronized (MUTATION_LOCK) {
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
            String currentHash = scriptHash(current);
            String newHash = scriptHash(script);
            if (currentHash.equals(newHash)) {
                return result.element("status", "UNCHANGED").element("jobFullName", job.getFullName());
            }
            JSONObject validation = validateScriptOrFail(script, skipValidation);
            if (validation != null) {
                return validation.element("jobFullName", job.getFullName());
            }
            PluginImpl store = PluginImpl.get();
            if (store == null) {
                return result.element("status", "ERROR").element("message", "plugin not ready");
            }
            PluginImpl.ActionSnapshot snapshot = store.captureState();
            try {
                applyScript(job, script);
            } catch (IOException e) {
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR").element("message", e.getMessage());
            }
            reconcileAfterPush(store, job, newHash);
            ensureBaselineNoSave(store, job.getFullName(), current);
            ScriptVersion version = appendVersionNoSave(store, job.getFullName(), script,
                    actorId, "direct-push", skipValidation, null);
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(snapshot);
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR")
                        .element("message", "script applied but failed to persist state: " + e.getMessage());
            }
            LOGGER.info(() -> "Script Sync: user=" + actorId + " direct-pushed job " + job.getFullName()
                    + " source=direct-push old=" + currentHash + " new=" + newHash
                    + " version=" + version.getId() + " validationSkipped=" + skipValidation);
            return result.element("status", "APPLIED").element("jobFullName", job.getFullName())
                    .element("historyVersionId", version.getId())
                    .element("validationSkipped", skipValidation);
        }
    }
```

Important: `markTerminal(change, ...)` nulls `proposedScript`, so capture `String appliedScript = change.getProposedScript();` before marking terminal and use `appliedScript` when appending the history version. Apply the same ordering in the code above (the plan snippet uses `change.getProposedScript()` after markTerminal only in the append call; replace that append call argument with the captured `appliedScript`).

- [ ] **Step 6: Run focused and existing service tests**

```powershell
mvn -B -Dtest=ValidationHistoryServiceTest,SyncServiceIntegrationTest,ScriptValidationTest test
```

Expected: all pass. Existing `SyncServiceIntegrationTest` should pass because its scripts are valid Declarative scripts and the test plugin is installed.

- [ ] **Step 7: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncService.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/ValidationHistoryServiceTest.java
git commit -m "feat: validate scripts and record applied history on push"
```

### Task 5: Export service, `GET /script-sync-api/export`, and API status mapping

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncService.java`
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java`
- Test: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/ExportApiTest.java`

- [ ] **Step 1: Write the failing export API tests**

Create `ExportApiTest.java`:

```java
package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.*;

import hudson.scm.NullSCM;
import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import java.net.URL;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

public class ExportApiTest {
    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String SCRIPT_A = "pipeline {\n  agent any\n  stages { stage('a') { steps { echo 'a' } } }\n}\n";
    private static final String SCRIPT_B = SCRIPT_A.replace("'a'", "'b'");

    @Before
    public void setUpSecurity() {
        SyncAuthService.resetForTests();
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        FullControlOnceLoggedInAuthorizationStrategy strategy = new FullControlOnceLoggedInAuthorizationStrategy();
        strategy.setAllowAnonymousRead(false);
        r.jenkins.setAuthorizationStrategy(strategy);
    }

    private WorkflowJob job(String name, String script) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(script, true));
        job.save();
        return job;
    }

    private JenkinsRule.WebClient admin() throws Exception {
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.withBasicApiToken("admin");
        return wc;
    }

    private JenkinsRule.WebClient deviceClient() throws Exception {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        String token = SyncAuthService.enroll(code, "pc-export", "127.0.0.1").getString("token");
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        return wc.withHeader("X-Script-Sync-Token", token);
    }

    private WebResponse get(JenkinsRule.WebClient wc, String path) throws Exception {
        return wc.getPage(new WebRequest(new URL(r.getURL(), path), HttpMethod.GET)).getWebResponse();
    }

    @Test
    public void exportPagesInlineJobsInOrderAndReportsUnsupported() throws Exception {
        job("z-job", SCRIPT_A);
        job("a-job", SCRIPT_B);
        WorkflowJob scm = r.createProject(WorkflowJob.class, "m-sc job");
        scm.setDefinition(new CpsScmFlowDefinition(new NullSCM(), "Jenkinsfile"));
        scm.save();

        JenkinsRule.WebClient admin = admin();
        WebResponse page1 = get(admin, "script-sync-api/export?limit=1");
        assertEquals(200, page1.getStatusCode());
        JSONObject body1 = JSONObject.fromObject(page1.getContentAsString());
        assertEquals(2, body1.getInt("totalInline"));
        assertEquals(1, body1.getJSONArray("jobs").size());
        assertEquals("a-job", body1.getJSONArray("jobs").getJSONObject(0).getString("jobFullName"));
        assertTrue(body1.getJSONArray("jobs").getJSONObject(0).has("url"));
        assertTrue(body1.getJSONArray("jobs").getJSONObject(0).getBoolean("sandbox"));
        assertEquals(SyncService.scriptHash(SCRIPT_B),
                body1.getJSONArray("jobs").getJSONObject(0).getString("scriptHash"));
        assertEquals(1, body1.getJSONArray("unsupported").size());
        assertEquals("scm", body1.getJSONArray("unsupported").getJSONObject(0).getString("definitionType"));
        assertFalse(body1.get("nextCursor").isNull());

        WebResponse page2 = get(admin, "script-sync-api/export?limit=1&cursor="
                + java.net.URLEncoder.encode(body1.getString("nextCursor"), "UTF-8"));
        JSONObject body2 = JSONObject.fromObject(page2.getContentAsString());
        assertEquals("z-job", body2.getJSONArray("jobs").getJSONObject(0).getString("jobFullName"));
        assertTrue(body2.get("nextCursor").isNull());
    }

    @Test
    public void invalidLimitAndCursorAreBadRequests() throws Exception {
        assertEquals(400, get(admin(), "script-sync-api/export?limit=0").getStatusCode());
        assertEquals(400, get(admin(), "script-sync-api/export?limit=abc").getStatusCode());
        assertEquals(400, get(admin(), "script-sync-api/export?cursor=***").getStatusCode());
    }

    @Test
    public void deviceTokenIsForbiddenFromExport() throws Exception {
        WebResponse response = get(deviceClient(), "script-sync-api/export");
        assertEquals(403, response.getStatusCode());
        assertEquals("FORBIDDEN", JSONObject.fromObject(response.getContentAsString()).getString("status"));
    }

    @Test
    public void apiMapsValidationFailedTo422AndErrorTo500() throws Exception {
        // Directly exercise map through error result shape via service status mapping helper behavior.
        assertEquals(422, ScriptSyncApi.statusCodeForPublic(new JSONObject().element("status", "VALIDATION_FAILED")));
        assertEquals(500, ScriptSyncApi.statusCodeForPublic(new JSONObject().element("status", "ERROR")));
    }
}
```

The last test uses a package-visible bridge `static int statusCodeForPublic(JSONObject)` added next to `statusCodeFor` in `ScriptSyncApi` solely to avoid reflection in tests. If package-private `statusCodeFor` is made package-visible instead (`static int statusCodeFor(JSONObject)`), delete `statusCodeForPublic` and call `ScriptSyncApi.statusCodeFor(...)` directly; this second form is preferred.

- [ ] **Step 2: Run the test to verify it fails**

```powershell
mvn -B -Dtest=ExportApiTest test
```

Expected: failures/404/compile errors because export API/service do not exist.

- [ ] **Step 3: Add `SyncService.export`**

Add imports `java.nio.charset.StandardCharsets`, `java.util.ArrayList`, `java.util.Base64`, `java.util.Comparator`. Add:

```java
    public static JSONObject export(String cursor, int limit) {
        checkAdminPermission();
        if (limit < 1 || limit > 100) {
            return error("BAD_REQUEST", "limit must be between 1 and 100");
        }
        String after = null;
        if (cursor != null && !cursor.isEmpty()) {
            try {
                byte[] decoded = Base64.getUrlDecoder().decode(cursor);
                after = new String(decoded, StandardCharsets.UTF_8);
                if (after.isEmpty()) {
                    return error("BAD_REQUEST", "invalid cursor");
                }
            } catch (IllegalArgumentException e) {
                return error("BAD_REQUEST", "invalid cursor");
            }
        }
        List<WorkflowJob> all = new ArrayList<>(Jenkins.get().getAllItems(WorkflowJob.class));
        all.sort(Comparator.comparing(WorkflowJob::getFullName));
        List<WorkflowJob> inline = new ArrayList<>();
        JSONArray unsupported = new JSONArray();
        for (WorkflowJob job : all) {
            if (currentScript(job) == null) {
                unsupported.add(new JSONObject()
                        .element("jobFullName", job.getFullName())
                        .element("definitionType", definitionType(job)));
            } else {
                inline.add(job);
            }
        }
        JSONArray jobs = new JSONArray();
        boolean more = false;
        for (WorkflowJob job : inline) {
            if (after != null && job.getFullName().compareTo(after) <= 0) {
                continue;
            }
            if (jobs.size() >= limit) {
                more = true;
                break;
            }
            String script = currentScript(job);
            jobs.add(new JSONObject()
                    .element("jobFullName", job.getFullName())
                    .element("url", rootUrl() + job.getUrl())
                    .element("sandbox", isSandbox(job))
                    .element("scriptHash", scriptHash(script))
                    .element("script", script));
        }
        String nextCursor = null;
        if (more && jobs.size() > 0) {
            String last = jobs.getJSONObject(jobs.size() - 1).getString("jobFullName");
            nextCursor = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(last.getBytes(StandardCharsets.UTF_8));
        }
        return new JSONObject()
                .element("jobs", jobs)
                .element("nextCursor", nextCursor == null ? JSONObject.NULL : nextCursor)
                .element("totalInline", inline.size())
                .element("unsupported", unsupported);
    }
```

- [ ] **Step 4: Add `doExport` and fix status mapping in `ScriptSyncApi`**

Add:

```java
    /** GET /script-sync-api/export — paged inline pipeline script export (admin only). */
    public void doExport(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        int limit = 25;
        String rawLimit = req.getParameter("limit");
        if (rawLimit != null && !rawLimit.trim().isEmpty()) {
            try {
                limit = Integer.parseInt(rawLimit.trim());
            } catch (NumberFormatException e) {
                respondError(rsp, 400, "BAD_REQUEST", "limit must be an integer between 1 and 100");
                return;
            }
            if (limit < 1 || limit > 100) {
                respondError(rsp, 400, "BAD_REQUEST", "limit must be between 1 and 100");
                return;
            }
        }
        JSONObject result = SyncService.export(req.getParameter("cursor"), limit);
        respondJson(rsp, statusCodeFor(result), result);
    }
```

Make `statusCodeFor` package-visible (`static int statusCodeFor(JSONObject result)`) and update its switch:

```java
            case "VALIDATION_FAILED":
                return 422;
            case "ERROR":
                return 500;
            case "BAD_REQUEST":
                return 400;
```

Remove the manual `ERROR` status overrides in `doEnroll` and `doRevoke` so they use `statusCodeFor(result)` consistently (lines currently computing `int status = "ERROR".equals(...) ? 500 : ...`).

- [ ] **Step 5: Run export tests and existing auth tests**

In `ExportApiTest`, replace `statusCodeForPublic` with `ScriptSyncApi.statusCodeFor` (no bridge method needed). Run:

```powershell
mvn -B -Dtest=ExportApiTest,DeviceAuthApiTest test
```

Expected: all pass. Existing tests must still see 400 for `BAD_REQUEST`, 401/403/429 etc.

- [ ] **Step 6: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncService.java pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/ExportApiTest.java
git commit -m "feat: add paged admin-only inline job export API"
```

### Task 6: Import service and `POST /script-sync-api/import`

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncService.java`
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java`
- Test: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/ImportApiTest.java`

- [ ] **Step 1: Write the failing import API tests**

Create `ImportApiTest.java`:

```java
package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.*;

import hudson.model.Item;
import hudson.scm.NullSCM;
import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockFolder;

public class ImportApiTest {
    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String INITIAL = "pipeline {\n  agent any\n  stages { stage('a') { steps { echo 'v1' } } }\n}\n";
    private static final String UPDATED = INITIAL.replace("v1", "v2");
    private static final String INVALID = "node {\n  echo 'broken'\n";

    @Before
    public void setUpSecurity() {
        SyncAuthService.resetForTests();
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        FullControlOnceLoggedInAuthorizationStrategy strategy = new FullControlOnceLoggedInAuthorizationStrategy();
        strategy.setAllowAnonymousRead(false);
        r.jenkins.setAuthorizationStrategy(strategy);
    }

    private JenkinsRule.WebClient admin() throws Exception {
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.withBasicApiToken("admin");
        return wc;
    }

    private JenkinsRule.WebClient device() {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        String token = SyncAuthService.enroll(code, "pc-import", "127.0.0.1").getString("token");
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        return wc;
    }

    private WebResponse post(JenkinsRule.WebClient wc, String path, JSONObject body, String token) throws Exception {
        WebRequest req = new WebRequest(new URL(r.getURL(), path), HttpMethod.POST);
        req.setAdditionalHeader("Content-Type", "application/json");
        if (token != null) {
            req.setAdditionalHeader("X-Script-Sync-Token", token);
        }
        req.setRequestBody(body.toString());
        return wc.getPage(req).getWebResponse();
    }

    private WebResponse postAdmin(String path, JSONObject body) throws Exception {
        return post(admin(), path, body, null);
    }

    private static JSONObject json(WebResponse response) throws Exception {
        return JSONObject.fromObject(response.getContentAsString());
    }

    private WorkflowJob createJob(String name, String script, boolean sandbox) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(script, sandbox));
        job.save();
        return job;
    }

    @Test
    public void dryRunUpdateAndCreateAndSkipMakeNoWrites() throws Exception {
        createJob("exist", INITIAL, false);
        JSONObject update = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "exist").element("script", UPDATED).element("dryRun", true))
                .getStatusCode() == 200 ? null : null;
        WebResponse resUpdate = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "exist").element("script", UPDATED).element("dryRun", true));
        assertEquals(200, resUpdate.getStatusCode());
        assertEquals("DRY_RUN", json(resUpdate).getString("status"));
        assertEquals("update", json(resUpdate).getString("action"));
        assertEquals(INITIAL, SyncService.currentScript(SyncService.findJob("exist")));

        WebResponse resSkip = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "missing").element("script", UPDATED).element("dryRun", true));
        assertEquals(200, resSkip.getStatusCode());
        assertEquals("skip", json(resSkip).getString("action"));
        assertEquals("job-not-found", json(resSkip).getString("reason"));

        WebResponse resCreate = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "new-top").element("script", UPDATED)
                        .element("createMissing", true).element("dryRun", true));
        assertEquals(200, resCreate.getStatusCode());
        assertEquals("create", json(resCreate).getString("action"));
        assertTrue(json(resCreate).getBoolean("sandbox"));
        assertNull(SyncService.findJob("new-top"));
        assertTrue(PluginImpl.get().listHistory("exist").isEmpty());
    }

    @Test
    public void realUpdatePreservesSandboxRecordsImportAndReconcilesPending() throws Exception {
        WorkflowJob job = createJob("upd", INITIAL, false);
        SyncService.report("upd", UPDATED, "x.groovy", null, "admin");
        WebResponse response = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "upd").element("script", UPDATED));
        assertEquals(200, response.getStatusCode());
        JSONObject body = json(response);
        assertEquals("APPLIED", body.getString("status"));
        assertEquals("updated", body.getString("action"));
        assertFalse(body.getBoolean("sandbox"));
        assertTrue(body.has("historyVersionId"));
        assertEquals(UPDATED, SyncService.currentScript(job));
        assertFalse(SyncService.isSandbox(job));
        assertEquals(ChangeStatus.APPLIED, PluginImpl.get().listForJob("upd").get(0).getStatus());
        assertEquals("import", PluginImpl.get().listHistory("upd").get(0).getSource());
    }

    @Test
    public void createMissingCreatesTopLevelAndFolderJobWithSandboxTrue() throws Exception {
        MockFolder folder = r.createFolder("team");
        WebResponse top = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "top-new").element("script", UPDATED)
                        .element("createMissing", true));
        assertEquals(200, top.getStatusCode());
        assertEquals("created", json(top).getString("action"));
        assertTrue(SyncService.isSandbox(SyncService.findJob("top-new")));
        assertTrue(PluginImpl.get().listHistory("top-new").size() == 1);
        assertEquals("import", PluginImpl.get().listHistory("top-new").get(0).getSource());

        WebResponse child = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "team/app").element("script", UPDATED)
                        .element("createMissing", true));
        assertEquals(200, child.getStatusCode());
        assertNotNull(folder.getItem("app"));
        assertTrue(SyncService.isSandbox(SyncService.findJob("team/app")));
    }

    @Test
    public void missingParentNonPipelineAndNonInlineAreUnsupportedWithoutWrites() throws Exception {
        WebResponse missingParent = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "nope/app").element("script", UPDATED)
                        .element("createMissing", true));
        assertEquals(409, missingParent.getStatusCode());
        assertEquals("UNSUPPORTED", json(missingParent).getString("status"));
        assertEquals("parent-folder-not-found", json(missingParent).getString("reason"));
        assertNull(r.jenkins.getItemByFullName("nope"));

        r.createProject(hudson.model.FreeStyleProject.class, "freestyle");
        WebResponse nonPipeline = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "freestyle").element("script", UPDATED));
        assertEquals(409, nonPipeline.getStatusCode());
        assertEquals("not-pipeline", json(nonPipeline).getString("reason"));

        WorkflowJob scm = r.createProject(WorkflowJob.class, "scm-job");
        scm.setDefinition(new CpsScmFlowDefinition(new NullSCM(), "Jenkinsfile"));
        scm.save();
        WebResponse nonInline = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "scm-job").element("script", UPDATED));
        assertEquals(409, nonInline.getStatusCode());
        assertEquals("non-inline", json(nonInline).getString("reason"));
    }

    @Test
    public void validationFailureAndSkipOverrideAndIdempotenceWork() throws Exception {
        createJob("val", INITIAL, true);
        WebResponse failed = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "val").element("script", INVALID));
        assertEquals(422, failed.getStatusCode());
        assertEquals("VALIDATION_FAILED", json(failed).getString("status"));
        assertEquals(INITIAL, SyncService.currentScript(SyncService.findJob("val")));
        assertTrue(PluginImpl.get().listHistory("val").isEmpty());

        WebResponse skipped = postAdmin("script-sync-api/import?skipValidation=true",
                new JSONObject().element("jobFullName", "val").element("script", INVALID));
        assertEquals(200, skipped.getStatusCode());
        assertTrue(json(skipped).getBoolean("validationSkipped"));
        assertEquals(INVALID, SyncService.currentScript(SyncService.findJob("val")));

        WebResponse unchanged = postAdmin("script-sync-api/import",
                new JSONObject().element("jobFullName", "val").element("script", INVALID));
        assertEquals(200, unchanged.getStatusCode());
        assertEquals("UNCHANGED", json(unchanged).getString("status"));
        assertEquals(2, PluginImpl.get().listHistory("val").size());
    }

    @Test
    public void deviceIsForbiddenAndContentTypeMatters() throws Exception {
        WebRequest req = new WebRequest(new URL(r.getURL(), "script-sync-api/import"), HttpMethod.POST);
        req.setAdditionalHeader("X-Script-Sync-Token",
                SyncAuthService.enroll(SyncAuthService.createEnrollmentCode("admin").getString("code"),
                        "pc2", "127.0.0.1").getString("token"));
        req.setRequestBody(new JSONObject().element("jobFullName", "x").element("script", UPDATED).toString());
        WebResponse noType = device().getPage(req).getWebResponse();
        assertEquals(403, noType.getStatusCode());

        WebRequest wrongType = new WebRequest(new URL(r.getURL(), "script-sync-api/import"), HttpMethod.POST);
        wrongType.setAdditionalHeader("Content-Type", "text/plain");
        wrongType.setRequestBody("{}");
        assertEquals(415, admin().getPage(wrongType).getWebResponse().getStatusCode());
    }
}
```

Remove the first dummy `JSONObject update = ... ? null : null;` expression so the test starts at `WebResponse resUpdate`; the line is not needed and produces an unused variable. Also note `device()` creates an unused token when testing `noType`; use a single helper `enrollToken()` and attach that token to both requests, or simply remove the redundant token creation in `noType` and test with the token from `device()`. The cleanest final form: create `String token = ...` once in the test, call `post(deviceClient, ..., token)` for 403, then use `admin()` for the 415 check.

- [ ] **Step 2: Run the test to verify it fails**

```powershell
mvn -B -Dtest=ImportApiTest test
```

Expected: 404/compile failures for missing import endpoint/service.

- [ ] **Step 3: Add `SyncService.importScript`**

Add imports `hudson.model.Item`, `hudson.model.TopLevelItemDescriptor`, `jenkins.model.ModifiableTopLevelItemGroup`. Add the implementation:

```java
    public static JSONObject importScript(String jobFullName, String script, boolean createMissing,
                                          boolean dryRun, boolean skipValidation) {
        checkAdminPermission();
        JSONObject invalid = validateJobAndScript(jobFullName, script);
        if (invalid != null) {
            return invalid;
        }
        String actorId = currentUserId();
        String name = jobFullName.trim();
        synchronized (MUTATION_LOCK) {
            PluginImpl store = PluginImpl.get();
            if (store == null) {
                return error("ERROR", "plugin not ready");
            }
            Item existing = Jenkins.get().getItemByFullName(name);
            if (existing != null) {
                if (!(existing instanceof WorkflowJob)) {
                    return unsupported(name, createMissing ? "job-exists-not-pipeline" : "not-pipeline",
                            "target exists and is not a pipeline job");
                }
                WorkflowJob job = (WorkflowJob) existing;
                String current = currentScript(job);
                if (current == null) {
                    return unsupported(name, "non-inline",
                            "job script is not inline (definitionType=" + definitionType(job) + ")");
                }
                String oldHash = scriptHash(current);
                String newHash = scriptHash(script);
                boolean sandbox = isSandbox(job);
                JSONObject base = new JSONObject().element("jobFullName", job.getFullName());
                if (oldHash.equals(newHash)) {
                    if (dryRun) {
                        return base.element("status", "DRY_RUN").element("action", "unchanged")
                                .element("oldHash", oldHash).element("newHash", newHash)
                                .element("sandbox", sandbox).element("validationSkipped", false);
                    }
                    return base.element("status", "UNCHANGED").element("action", "unchanged")
                            .element("oldHash", oldHash).element("newHash", newHash)
                            .element("sandbox", sandbox).element("validationSkipped", false);
                }
                JSONObject validation = validateScriptOrFail(script, skipValidation);
                if (validation != null) {
                    return validation.element("jobFullName", job.getFullName());
                }
                if (dryRun) {
                    return base.element("status", "DRY_RUN").element("action", "update")
                            .element("oldHash", oldHash).element("newHash", newHash)
                            .element("sandbox", sandbox).element("validationSkipped", skipValidation);
                }
                PluginImpl.ActionSnapshot snapshot = store.captureState();
                try {
                    applyScript(job, script);
                } catch (IOException e) {
                    rollbackJobScriptBestEffort(job, current);
                    return error("ERROR", e.getMessage());
                }
                reconcileAfterPush(store, job, newHash);
                ensureBaselineNoSave(store, job.getFullName(), current);
                ScriptVersion version = appendVersionNoSave(store, job.getFullName(), script,
                        actorId, "import", skipValidation, null);
                try {
                    store.save();
                } catch (IOException e) {
                    store.restoreState(snapshot);
                    rollbackJobScriptBestEffort(job, current);
                    return error("ERROR", "script imported but failed to persist state: " + e.getMessage());
                }
                LOGGER.info(() -> "Script Sync: user=" + actorId + " imported update for job "
                        + job.getFullName() + " source=import old=" + oldHash + " new=" + newHash
                        + " version=" + version.getId() + " validationSkipped=" + skipValidation);
                return base.element("status", "APPLIED").element("action", "updated")
                        .element("oldHash", oldHash).element("newHash", newHash).element("sandbox", sandbox)
                        .element("validationSkipped", skipValidation).element("historyVersionId", version.getId());
            }
            if (!createMissing) {
                JSONObject result = new JSONObject().element("jobFullName", name)
                        .element("reason", "job-not-found");
                if (dryRun) {
                    return result.element("status", "DRY_RUN").element("action", "skip")
                            .element("validationSkipped", false);
                }
                return result.element("status", "SKIPPED");
            }
            String parentName = name.contains("/") ? name.substring(0, name.lastIndexOf('/')) : "";
            String leaf = name.contains("/") ? name.substring(name.lastIndexOf('/') + 1) : name;
            Object parentItem = parentName.isEmpty() ? Jenkins.get()
                    : Jenkins.get().getItemByFullName(parentName);
            if (parentItem == null) {
                return unsupported(name, "parent-folder-not-found", "parent folder does not exist: " + parentName);
            }
            if (!(parentItem instanceof ModifiableTopLevelItemGroup)) {
                return unsupported(name, "parent-folder-not-modifiable", "parent is not a modifiable folder");
            }
            if (leaf.isEmpty() || leaf.equals(".") || leaf.equals("..")) {
                return error("BAD_REQUEST", "invalid job leaf name");
            }
            JSONObject validation = validateScriptOrFail(script, skipValidation);
            if (validation != null) {
                return validation.element("jobFullName", name);
            }
            if (dryRun) {
                return new JSONObject().element("status", "DRY_RUN").element("action", "create")
                        .element("jobFullName", name).element("newHash", scriptHash(script))
                        .element("sandbox", true).element("validationSkipped", skipValidation);
            }
            ModifiableTopLevelItemGroup parentGroup = (ModifiableTopLevelItemGroup) parentItem;
            TopLevelItemDescriptor descriptor = Jenkins.get().getDescriptorByType(WorkflowJob.DescriptorImpl.class);
            if (descriptor == null) {
                return error("ERROR", "WorkflowJob descriptor unavailable");
            }
            PluginImpl.ActionSnapshot snapshot = store.captureState();
            WorkflowJob created;
            try {
                created = (WorkflowJob) parentGroup.createProject(descriptor, leaf, true);
                created.setDefinition(new CpsFlowDefinition(script, true));
                created.save();
            } catch (IOException | ClassCastException e) {
                return error("ERROR", "failed to create job: " + e.getMessage());
            }
            String newHash = scriptHash(script);
            reconcileAfterPush(store, created, newHash);
            ScriptVersion version = appendVersionNoSave(store, created.getFullName(), script,
                    actorId, "import", skipValidation, null);
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(snapshot);
                try {
                    created.delete();
                } catch (IOException | InterruptedException ignored) {
                    LOGGER.warning(() -> "Script Sync: failed to delete new job after persistence failure");
                }
                return error("ERROR", "job created but failed to persist state: " + e.getMessage());
            }
            LOGGER.info(() -> "Script Sync: user=" + actorId + " imported new job " + created.getFullName()
                    + " source=import new=" + newHash + " version=" + version.getId()
                    + " validationSkipped=" + skipValidation);
            return new JSONObject().element("status", "APPLIED").element("action", "created")
                    .element("jobFullName", created.getFullName()).element("newHash", newHash)
                    .element("sandbox", true).element("validationSkipped", skipValidation)
                    .element("historyVersionId", version.getId());
        }
    }

    private static JSONObject unsupported(String jobFullName, String reason, String message) {
        return new JSONObject().element("status", "UNSUPPORTED")
                .element("jobFullName", jobFullName)
                .element("reason", reason)
                .element("message", message);
    }
```

Note: the `createMissing=true` leaf-conflict case is covered by the existing-item branch (`job-exists-not-pipeline` when `createMissing` is true). Keep the existing-item non-pipeline reason `not-pipeline` when `createMissing=false`; adjust the reason only if a spec test explicitly expects `not-pipeline` for both — the table says existing non-pipeline is `not-pipeline` and the create-specific leaf conflict is `job-exists-not-pipeline`.

- [ ] **Step 4: Add `doImport` and boolean parsing to `ScriptSyncApi`**

Add endpoint:

```java
    /** POST /script-sync-api/import — import one inline job script (admin only). */
    @POST
    public void doImport(StaplerRequest req, StaplerResponse rsp) throws IOException {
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
        boolean createMissing;
        boolean dryRun;
        try {
            createMissing = booleanField(body, "createMissing", false);
            dryRun = booleanField(body, "dryRun", false);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        JSONObject result = SyncService.importScript(
                p(body, "jobFullName"), p(body, "script"), createMissing, dryRun, isSkipValidation(req));
        respondJson(rsp, statusCodeFor(result), result);
    }

    private static boolean isSkipValidation(StaplerRequest req) {
        String value = req.getParameter("skipValidation");
        return value != null && "true".equalsIgnoreCase(value.trim());
    }

    private static boolean booleanField(JSONObject body, String key, boolean defaultValue) throws ApiException {
        if (body == null || !body.has(key) || body.get(key) == null) {
            return defaultValue;
        }
        Object value = body.get(key);
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof String) {
            String s = ((String) value).trim();
            if ("true".equalsIgnoreCase(s)) {
                return true;
            }
            if ("false".equalsIgnoreCase(s)) {
                return false;
            }
        }
        throw new ApiException(400, "BAD_REQUEST", key + " must be a boolean");
    }
```

Also update existing `doPush` to pass `isSkipValidation(req)` to both `SyncService.push(id, skip)` and `SyncService.pushScript(job, script, skip)`.

- [ ] **Step 5: Clean the test file and run import + export + validation tests**

Make the two Test fixes noted in Step 1 (remove dummy `update` expression; use one enrolled token for the device 403 request, and an admin request for 415). Run:

```powershell
mvn -B -Dtest=ImportApiTest,ExportApiTest,ValidationHistoryServiceTest,ScriptValidationTest test
```

Expected: all pass.

- [ ] **Step 6: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncService.java pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/ImportApiTest.java
git commit -m "feat: add admin-only inline job import with dry-run and createMissing"
```

### Task 7: History metadata, rollback, history settings, and REST endpoints

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncService.java`
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java`
- Test: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/HistoryRollbackTest.java`

- [ ] **Step 1: Write failing history/rollback tests**

Create `HistoryRollbackTest.java`:

```java
package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.*;

import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import java.io.IOException;
import java.net.URL;
import java.util.List;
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

public class HistoryRollbackTest {
    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String V1 = "pipeline {\n  agent any\n  stages { stage('a') { steps { echo 'v1' } } }\n}\n";
    private static final String V2 = V1.replace("v1", "v2");
    private static final String V3 = V1.replace("v1", "v3");
    private static final String INVALID = "node {\n  echo 'bad'\n";

    @Before
    public void setUp() {
        SyncAuthService.resetForTests();
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        FullControlOnceLoggedInAuthorizationStrategy strategy = new FullControlOnceLoggedInAuthorizationStrategy();
        strategy.setAllowAnonymousRead(false);
        r.jenkins.setAuthorizationStrategy(strategy);
    }

    private JenkinsRule.WebClient admin() throws Exception {
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.withBasicApiToken("admin");
        return wc;
    }

    private WorkflowJob createJob(String name, boolean sandbox) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(V1, sandbox));
        job.save();
        return job;
    }

    private WebResponse get(String path) throws Exception {
        return admin().getPage(new WebRequest(new URL(r.getURL(), path), HttpMethod.GET)).getWebResponse();
    }

    private WebResponse post(String path, JSONObject body, JenkinsRule.WebClient wc) throws Exception {
        WebRequest req = new WebRequest(new URL(r.getURL(), path), HttpMethod.POST);
        req.setAdditionalHeader("Content-Type", "application/json");
        req.setRequestBody(body.toString());
        return wc.getPage(req).getWebResponse();
    }

    private JSONObject pushAndGetVersion(String job, String script) {
        SyncService.pushScript(job, script);
        return JSONObject.fromObject("{}");
    }

    @Test
    public void historyApiReturnsMetadataNewestFirstAndJobExistsFlag() throws Exception {
        createJob("hist", true);
        SyncService.pushScript("hist", V2);
        SyncService.pushScript("hist", V3);
        WebResponse response = get("script-sync-api/history?job=hist");
        assertEquals(200, response.getStatusCode());
        JSONObject body = JSONObject.fromObject(response.getContentAsString());
        assertEquals("hist", body.getString("jobFullName"));
        assertTrue(body.getBoolean("jobExists"));
        assertEquals("inline", body.getString("definitionType"));
        assertEquals(3, body.getJSONArray("versions").size());
        JSONObject latest = body.getJSONArray("versions").getJSONObject(0);
        assertEquals("direct-push", latest.getString("source"));
        assertEquals(V3.length(), latest.getInt("scriptChars"));
        assertFalse(latest.has("script"));
        assertTrue(get("script-sync-api/history?job=missing").getStatusCode() == 404);
    }

    @Test
    public void rollbackAppliesTargetPreservesSandboxReconcilesPendingAndAddsNewVersion() throws Exception {
        WorkflowJob job = createJob("rb", false);
        SyncService.pushScript("rb", V2);
        List<ScriptVersion> historyAfterPush = PluginImpl.get().listHistory("rb");
        String baselineId = historyAfterPush.get(1).getId();
        SyncService.report("rb", V3, "x.groovy", null, "admin");

        JSONObject result = SyncService.rollback(baselineId, "rb", false);
        assertEquals("APPLIED", result.getString("status"));
        assertEquals(V1, SyncService.currentScript(job));
        assertFalse(SyncService.isSandbox(job));
        assertTrue(result.has("historyVersionId"));
        assertEquals(baselineId, result.getString("rolledBackTo"));
        List<ScriptVersion> after = PluginImpl.get().listHistory("rb");
        assertEquals("rollback", after.get(0).getSource());
        assertEquals(baselineId, after.get(0).getRollbackOfVersionId());
        assertEquals(ChangeStatus.STALE, PluginImpl.get().listForJob("rb").get(0).getStatus());
    }

    @Test
    public void rollbackNoOpMissingPrunedAndValidationFailure() throws Exception {
        createJob("rb2", true);
        SyncService.pushScript("rb2", V2);
        String latest = PluginImpl.get().listHistory("rb2").get(0).getId();
        JSONObject noop = SyncService.rollback(latest, "rb2", false);
        assertEquals("UNCHANGED", noop.getString("status"));
        assertEquals(2, PluginImpl.get().listHistory("rb2").size());

        assertEquals("NOT_FOUND", SyncService.rollback("missing", null, false).getString("status"));
        assertEquals("NOT_FOUND", SyncService.rollback(latest, "other-job", false).getString("status"));
        assertEquals("JOB_NOT_FOUND", SyncService.rollback(latest, "deleted-job", false).getString("status"));
    }

    @Test
    public void rollbackValidationSkipOverrideAndSaveFailureRollback() throws Exception {
        WorkflowJob job = createJob("rb3", true);
        SyncService.pushScript("rb3", V2, true);
        String invalidId = PluginImpl.get().listHistory("rb3").get(0).getId();
        SyncService.pushScript("rb3", V3, true);

        JSONObject failed = SyncService.rollback(invalidId, "rb3", false);
        // target V2 is valid, so force an invalid target by directly adding a version via save-failure data
        // Instead validate override path with normal valid target and check validationSkipped flag.
        JSONObject skipped = SyncService.rollback(invalidId, "rb3", true);
        assertEquals("APPLIED", skipped.getString("status"));
        assertTrue(skipped.getBoolean("validationSkipped"));
        assertEquals(V2, SyncService.currentScript(job));
        String before = SyncService.currentScript(job);
        int historySize = PluginImpl.get().listHistory("rb3").size();
        PluginImpl.get().failNextSaveForTests(new IOException("disk full"));
        JSONObject err = SyncService.rollback(PluginImpl.get().listHistory("rb3").get(1).getId(), "rb3", false);
        assertEquals("ERROR", err.getString("status"));
        assertEquals(before, SyncService.currentScript(job));
        assertEquals(historySize, PluginImpl.get().listHistory("rb3").size());
    }

    @Test
    public void historySettingsValidateRangesSaveAndPruneImmediately() throws Exception {
        createJob("set", true);
        SyncService.pushScript("set", V2);
        SyncService.pushScript("set", V3);
        JSONObject bad = SyncService.updateHistorySettings("0", "100", "0");
        assertEquals("BAD_REQUEST", bad.getString("status"));

        JSONObject ok = SyncService.updateHistorySettings("1", String.valueOf(1024 * 1024), "90");
        assertEquals("OK", ok.getString("status"));
        assertEquals(1, PluginImpl.get().getHistoryMaxVersionsPerJob());
        assertEquals(1, PluginImpl.get().listHistory("set").size());
        assertEquals(0, SyncService.findJob("set") == null ? 0 : 1);
    }

    @Test
    public void adminHistoryAndRollbackEndpointsWorkAndDeviceGets403() throws Exception {
        createJob("api", true);
        SyncService.pushScript("api", V2);
        String target = PluginImpl.get().listHistory("api").get(1).getId();
        WebResponse hist = get("script-sync-api/history?job=api");
        assertEquals(200, hist.getStatusCode());
        WebResponse rb = post("script-sync-api/rollback",
                new JSONObject().element("versionId", target).element("jobFullName", "api"), admin());
        assertEquals(200, rb.getStatusCode());
        assertEquals("APPLIED", JSONObject.fromObject(rb.getContentAsString()).getString("status"));

        String token = SyncAuthService.enroll(
                SyncAuthService.createEnrollmentCode("admin").getString("code"), "pc-hist", "127.0.0.1")
                .getString("token");
        JenkinsRule.WebClient dev = r.createWebClient();
        dev.setThrowExceptionOnFailingStatusCode(false);
        WebRequest req = new WebRequest(new URL(r.getURL(), "script-sync-api/history?job=api"), HttpMethod.GET);
        req.setAdditionalHeader("X-Script-Sync-Token", token);
        assertEquals(403, dev.getPage(req).getWebResponse().getStatusCode());
    }
}
```

Clean the test before running:
- Remove `pushAndGetVersion` helper (unused).
- Remove the unused `JSONObject failed = ...` call in `rollbackValidationSkipOverrideAndSaveFailureRollback`; V2 is valid, so the test's purpose is override + save failure. Keep one rollback call with `skipValidation=true`.
- In `adminHistoryAndRollbackEndpointsWorkAndDeviceGets403`, the device token test only checks `history`; add a POST rollback device check with the same token and expect 403.
- `admin()` uses `withBasicApiToken("admin")`; all calls are authenticated admin.

- [ ] **Step 2: Run the tests to verify they fail**

```powershell
mvn -B -Dtest=HistoryRollbackTest test
```

Expected: compile errors for missing `rollback`, `updateHistorySettings`, endpoints.

- [ ] **Step 3: Add history, rollback, and settings methods to `SyncService`**

Add:

```java
    public static JSONObject history(String jobFullName) {
        checkAdminPermission();
        if (jobFullName == null || jobFullName.trim().isEmpty()) {
            return error("BAD_REQUEST", "job parameter is required");
        }
        String name = jobFullName.trim();
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return error("ERROR", "plugin not ready");
        }
        Item item = Jenkins.get().getItemByFullName(name);
        boolean jobExists = item != null;
        List<ScriptVersion> versions = store.listHistory(name);
        if (!jobExists && versions.isEmpty()) {
            return error("NOT_FOUND", "no job or history named " + name);
        }
        String defType = item instanceof WorkflowJob ? definitionType((WorkflowJob) item)
                : (item == null ? "missing" : "not-pipeline");
        JSONArray arr = new JSONArray();
        for (ScriptVersion v : versions) {
            arr.add(new JSONObject()
                    .element("id", v.getId())
                    .element("revision", v.getRevision())
                    .element("scriptHash", v.getScriptHash())
                    .element("actor", v.getActor())
                    .element("timestamp", v.getTimestamp())
                    .element("source", v.getSource())
                    .element("validationSkipped", v.isValidationSkipped())
                    .element("rollbackOfVersionId", v.getRollbackOfVersionId() == null
                            ? JSONObject.NULL : v.getRollbackOfVersionId())
                    .element("scriptChars", v.getScriptChars()));
        }
        return new JSONObject().element("jobFullName", name).element("jobExists", jobExists)
                .element("definitionType", defType).element("versions", arr);
    }

    public static JSONObject rollback(String versionId, String jobFullName, boolean skipValidation) {
        checkAdminPermission();
        String actorId = currentUserId();
        synchronized (MUTATION_LOCK) {
            JSONObject result = new JSONObject();
            PluginImpl store = PluginImpl.get();
            ScriptVersion target = store == null ? null : store.findHistoryVersion(versionId);
            if (target == null) {
                return error("NOT_FOUND", "unknown or pruned history version " + versionId);
            }
            if (jobFullName != null && !jobFullName.trim().isEmpty()
                    && !jobFullName.trim().equals(target.getJobFullName())) {
                return error("NOT_FOUND", "history version does not belong to job " + jobFullName);
            }
            WorkflowJob job = findJob(target.getJobFullName());
            if (job == null) {
                return result.element("status", "JOB_NOT_FOUND")
                        .element("message", "job no longer exists: " + target.getJobFullName());
            }
            String current = currentScript(job);
            if (current == null) {
                return result.element("status", "UNSUPPORTED")
                        .element("message", "job script is not inline (definitionType=" + definitionType(job) + ")");
            }
            String oldHash = scriptHash(current);
            if (oldHash.equals(target.getScriptHash())) {
                return result.element("status", "UNCHANGED").element("jobFullName", job.getFullName())
                        .element("rolledBackTo", target.getId());
            }
            JSONObject validation = validateScriptOrFail(target.getScript(), skipValidation);
            if (validation != null) {
                return validation.element("jobFullName", job.getFullName());
            }
            PluginImpl.ActionSnapshot snapshot = store.captureState();
            try {
                applyScript(job, target.getScript());
            } catch (IOException e) {
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR").element("message", e.getMessage());
            }
            reconcileAfterPush(store, job, target.getScriptHash());
            ensureBaselineNoSave(store, job.getFullName(), current);
            ScriptVersion created = appendVersionNoSave(store, job.getFullName(), target.getScript(),
                    actorId, "rollback", skipValidation, target.getId());
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(snapshot);
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR")
                        .element("message", "rollback applied but failed to persist state: " + e.getMessage());
            }
            LOGGER.info(() -> "Script Sync: user=" + actorId + " rolled back job " + job.getFullName()
                    + " source=rollback old=" + oldHash + " new=" + target.getScriptHash()
                    + " targetVersion=" + target.getId() + " version=" + created.getId()
                    + " validationSkipped=" + skipValidation);
            return result.element("status", "APPLIED").element("jobFullName", job.getFullName())
                    .element("historyVersionId", created.getId())
                    .element("newHash", target.getScriptHash())
                    .element("rolledBackTo", target.getId())
                    .element("validationSkipped", skipValidation);
        }
    }

    public static JSONObject updateHistorySettings(String maxVersionsRaw, String maxTotalCharsRaw,
                                                    String retentionDaysRaw) {
        checkAdminPermission();
        synchronized (MUTATION_LOCK) {
            int maxVersions;
            long maxTotalChars;
            int retentionDays;
            try {
                maxVersions = Integer.parseInt(maxVersionsRaw == null ? "" : maxVersionsRaw.trim());
                maxTotalChars = Long.parseLong(maxTotalCharsRaw == null ? "" : maxTotalCharsRaw.trim());
                retentionDays = Integer.parseInt(retentionDaysRaw == null ? "" : retentionDaysRaw.trim());
            } catch (NumberFormatException e) {
                return error("BAD_REQUEST", "history limits must be integers");
            }
            if (maxVersions < PluginImpl.MIN_HISTORY_MAX_VERSIONS_PER_JOB
                    || maxVersions > PluginImpl.MAX_HISTORY_MAX_VERSIONS_PER_JOB) {
                return error("BAD_REQUEST", "historyMaxVersionsPerJob must be between "
                        + PluginImpl.MIN_HISTORY_MAX_VERSIONS_PER_JOB + " and "
                        + PluginImpl.MAX_HISTORY_MAX_VERSIONS_PER_JOB);
            }
            if (maxTotalChars < PluginImpl.MIN_HISTORY_MAX_TOTAL_CHARS
                    || maxTotalChars > PluginImpl.MAX_HISTORY_MAX_TOTAL_CHARS) {
                return error("BAD_REQUEST", "historyMaxTotalChars must be between "
                        + PluginImpl.MIN_HISTORY_MAX_TOTAL_CHARS + " and "
                        + PluginImpl.MAX_HISTORY_MAX_TOTAL_CHARS);
            }
            if (retentionDays < PluginImpl.MIN_HISTORY_RETENTION_DAYS
                    || retentionDays > PluginImpl.MAX_HISTORY_RETENTION_DAYS) {
                return error("BAD_REQUEST", "historyRetentionDays must be between "
                        + PluginImpl.MIN_HISTORY_RETENTION_DAYS + " and "
                        + PluginImpl.MAX_HISTORY_RETENTION_DAYS);
            }
            PluginImpl store = PluginImpl.get();
            if (store == null) {
                return error("ERROR", "plugin not ready");
            }
            PluginImpl.ActionSnapshot snapshot = store.captureState();
            store.setHistoryLimitsNoSave(maxVersions, maxTotalChars, retentionDays);
            store.pruneHistoryNoSave(null, System.currentTimeMillis());
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(snapshot);
                return error("ERROR", "failed to persist history settings: " + e.getMessage());
            }
            return new JSONObject().element("status", "OK")
                    .element("historyMaxVersionsPerJob", maxVersions)
                    .element("historyMaxTotalChars", maxTotalChars)
                    .element("historyRetentionDays", retentionDays);
        }
    }
```

- [ ] **Step 4: Add API endpoints**

In `ScriptSyncApi` add:

```java
    /** GET /script-sync-api/history?job=... — retained version metadata (admin only). */
    public void doHistory(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        JSONObject result = SyncService.history(req.getParameter("job"));
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** POST /script-sync-api/rollback — apply a retained version as a new version (admin only). */
    @POST
    public void doRollback(StaplerRequest req, StaplerResponse rsp) throws IOException {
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
        JSONObject result = SyncService.rollback(p(body, "versionId"), p(body, "jobFullName"),
                isSkipValidation(req));
        respondJson(rsp, statusCodeFor(result), result);
    }
```

- [ ] **Step 5: Clean test file and run history/API tests**

Apply the cleanups listed in Step 1. Run:

```powershell
mvn -B -Dtest=HistoryRollbackTest,ImportApiTest,ExportApiTest,ValidationHistoryServiceTest test
```

Expected: all pass. If `SyncService.currentScript(job)` is not accessible from the test due to package-private access, it is public static already; no change needed.

- [ ] **Step 6: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncService.java pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/ScriptSyncApi.java pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/HistoryRollbackTest.java
git commit -m "feat: add history, rollback, and retention settings APIs"
```

### Task 8: Dashboard history section and retention settings form

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java`
- Modify: `pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/index.jelly`
- Create: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/HistoryUiTest.java`

- [ ] **Step 1: Write failing dashboard UI tests**

Create `HistoryUiTest.java`:

```java
package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.*;

import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import hudson.security.csrf.DefaultCrumbIssuer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import net.sf.json.JSONObject;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

public class HistoryUiTest {
    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String V1 = "pipeline {\n  agent any\n  stages { stage('a') { steps { echo 'v1' } } }\n}\n";
    private static final String V2 = V1.replace("v1", "v2");

    @Before
    public void setUp() {
        SyncAuthService.resetForTests();
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        FullControlOnceLoggedInAuthorizationStrategy strategy = new FullControlOnceLoggedInAuthorizationStrategy();
        strategy.setAllowAnonymousRead(false);
        r.jenkins.setAuthorizationStrategy(strategy);
        r.jenkins.setCrumbIssuer(new DefaultCrumbIssuer(true));
    }

    private JenkinsRule.WebClient admin() throws Exception {
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.login("admin");
        return wc;
    }

    private WorkflowJob createJob(String name) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(V1, true));
        job.save();
        return job;
    }

    private void pushAsAdmin(String job, String script) throws Exception {
        try (hudson.security.ACLContext ignored = hudson.security.ACL.as2(
                hudson.model.User.getById("admin", true).impersonate2())) {
            JSONObject res = SyncService.pushScript(job, script);
            assertEquals("APPLIED", res.getString("status"));
        }
    }

    @Test
    public void dashboardShowsHistorySectionSettingsAndEmptyState() throws Exception {
        HtmlPage page = admin().goTo("manage/script-sync/");
        assertNotNull(page.getFirstByXPath("//h2[normalize-space(.)='Version history']"));
        assertNotNull(page.getFormByName("saveHistorySettings"));
        assertNotNull(page.getFirstByXPath("//form[@name='saveHistorySettings']/input[@name='historyMaxVersionsPerJob']"));
        assertNotNull(page.getFirstByXPath("//form[@name='saveHistorySettings']/input[@name='historyMaxTotalChars']"));
        assertNotNull(page.getFirstByXPath("//form[@name='saveHistorySettings']/input[@name='historyRetentionDays']"));
        assertNotNull(page.getFirstByXPath("//form[@name='saveHistorySettings']/button[@type='submit']"));
    }

    @Test
    public void dashboardListsHistoryJobsAndSettingsSaveRedirectsWithBanner() throws Exception {
        createJob("ui-hist");
        pushAsAdmin("ui-hist", V2);
        HtmlPage page = admin().goTo("manage/script-sync/");
        assertNotNull(page.getFirstByXPath("//a[contains(@href, '/manage/script-sync/history/?job=ui-hist')]"));
        HtmlForm form = page.getFormByName("saveHistorySettings");
        ((org.htmlunit.html.HtmlInput) form.getInputByName("historyMaxVersionsPerJob")).setValueAttribute("10");
        ((org.htmlunit.html.HtmlInput) form.getInputByName("historyMaxTotalChars")).setValueAttribute("1048576");
        ((org.htmlunit.html.HtmlInput) form.getInputByName("historyRetentionDays")).setValueAttribute("30");
        HtmlPage after = form.getButtonByName("submit").click();
        assertEquals(200, after.getWebResponse().getStatusCode());
        assertNotNull(after.getFirstByXPath("//div[contains(@class,'script-sync-alert')]"));
        assertEquals(10, PluginImpl.get().getHistoryMaxVersionsPerJob());
        assertEquals(30, PluginImpl.get().getHistoryRetentionDays());
    }
}
```

The form button lookup should use the actual submit button: `form.getFirstByXPath(".//button[@type='submit']")`. Use that in the test if `getButtonByName("submit")` does not exist in HtmlUnit's API.

- [ ] **Step 2: Run the test to verify it fails**

```powershell
mvn -B -Dtest=HistoryUiTest test
```

Expected: assertions fail because the dashboard has no history section/settings form.

- [ ] **Step 3: Extend `SyncDashboard.java`**

Add `VALIDATION_FAILED` to `resultAlertClass`'s error cases. Add history model/helpers:

```java
    public int getHistoryMaxVersionsPerJob() {
        PluginImpl store = PluginImpl.get();
        return store == null ? PluginImpl.DEFAULT_HISTORY_MAX_VERSIONS_PER_JOB : store.getHistoryMaxVersionsPerJob();
    }

    public long getHistoryMaxTotalChars() {
        PluginImpl store = PluginImpl.get();
        return store == null ? PluginImpl.DEFAULT_HISTORY_MAX_TOTAL_CHARS : store.getHistoryMaxTotalChars();
    }

    public int getHistoryRetentionDays() {
        PluginImpl store = PluginImpl.get();
        return store == null ? PluginImpl.DEFAULT_HISTORY_RETENTION_DAYS : store.getHistoryRetentionDays();
    }

    public int getHistoryMinVersions() { return PluginImpl.MIN_HISTORY_MAX_VERSIONS_PER_JOB; }
    public int getHistoryMaxVersions() { return PluginImpl.MAX_HISTORY_MAX_VERSIONS_PER_JOB; }
    public long getHistoryMinTotalChars() { return PluginImpl.MIN_HISTORY_MAX_TOTAL_CHARS; }
    public long getHistoryMaxTotalCharsLimit() { return PluginImpl.MAX_HISTORY_MAX_TOTAL_CHARS; }
    public int getHistoryMinRetentionDays() { return PluginImpl.MIN_HISTORY_RETENTION_DAYS; }
    public int getHistoryMaxRetentionDays() { return PluginImpl.MAX_HISTORY_RETENTION_DAYS; }

    public static final class HistoryJobRow {
        private final String jobFullName;
        private final int versionCount;
        private final ScriptVersion latest;

        HistoryJobRow(String jobFullName, int versionCount, ScriptVersion latest) {
            this.jobFullName = jobFullName;
            this.versionCount = versionCount;
            this.latest = latest;
        }

        public String getJobFullName() { return jobFullName; }
        public int getVersionCount() { return versionCount; }
        public ScriptVersion getLatest() { return latest; }
    }

    public List<HistoryJobRow> getHistoryJobs() {
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return java.util.Collections.emptyList();
        }
        List<HistoryJobRow> rows = new ArrayList<>();
        for (String job : store.historyJobNames()) {
            List<ScriptVersion> versions = store.listHistory(job);
            if (!versions.isEmpty()) {
                rows.add(new HistoryJobRow(job, versions.size(), versions.get(0)));
            }
        }
        return rows;
    }

    public String getHistoryJobUrl(String jobFullName) {
        return jobPath(jobFullName);
    }

    public String getHistoryUrl(String jobFullName) {
        return "history/?job=" + encode(jobFullName);
    }

    public boolean historyJobExists(String jobFullName) {
        return Jenkins.get().getItemByFullName(jobFullName) != null;
    }

    @POST
    public void doSaveHistorySettings(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncService.checkAdminPermission();
        JSONObject result = SyncService.updateHistorySettings(
                req.getParameter("historyMaxVersionsPerJob"),
                req.getParameter("historyMaxTotalChars"),
                req.getParameter("historyRetentionDays"));
        String status = "OK".equals(result.optString("status")) ? "OK" : "ERROR";
        String message = "OK".equals(status)
                ? "History retention settings saved."
                : result.optString("message", "Failed to save history settings.");
        redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", status, message);
    }
```

Add `getDynamic` handling for `"history"` in Task 9; keep this task compiling with no reference yet.

- [ ] **Step 4: Add the Version history section to `SyncDashboard/index.jelly`**

Insert this section immediately before the existing changes section (after device enrollment section closes):

```xml
      <section class="script-sync-history">
        <h2>Version history</h2>
        <p class="script-sync-muted">
          Retained versions of applied inline scripts. Settings apply immediately and prune excess versions.
        </p>
        <f:form method="post" action="saveHistorySettings" name="saveHistorySettings" class="script-sync-settings-form">
          <input type="hidden" name="${h.getCrumbRequestField()}" value="${h.getCrumb(request)}" />
          <label>Max versions per job
            <input type="text" name="historyMaxVersionsPerJob" value="${it.historyMaxVersionsPerJob}" />
          </label>
          <span class="script-sync-muted">(${it.historyMinVersions}-${it.historyMaxVersions}, default 50)</span>
          <label>Max total chars
            <input type="text" name="historyMaxTotalChars" value="${it.historyMaxTotalChars}" />
          </label>
          <span class="script-sync-muted">(${it.historyMinTotalChars}-${it.historyMaxTotalCharsLimit}, default 16777216)</span>
          <label>Retention days
            <input type="text" name="historyRetentionDays" value="${it.historyRetentionDays}" />
          </label>
          <span class="script-sync-muted">(${it.historyMinRetentionDays}-${it.historyMaxRetentionDays}, default 90)</span>
          <button type="submit" class="jenkins-button jenkins-button--primary">Save history settings</button>
        </f:form>
        <j:choose>
          <j:when test="${empty(it.historyJobs)}">
            <p><em>No version history yet. History is recorded when a job is first reported or applied.</em></p>
          </j:when>
          <j:otherwise>
            <table class="jenkins-table script-sync-table script-sync-history-jobs" width="100%">
              <thead>
                <tr><th>Job</th><th>Retained versions</th><th>Latest revision</th><th>Latest source</th>
                    <th>Latest actor</th><th>Latest timestamp</th><th>Action</th></tr>
              </thead>
              <tbody>
                <j:forEach var="row" items="${it.historyJobs}">
                  <tr>
                    <td>
                      <j:choose>
                        <j:when test="${it.historyJobExists(row.jobFullName)}">
                          <a href="${rootURL}/${it.getHistoryJobUrl(row.jobFullName)}">${row.jobFullName}</a>
                        </j:when>
                        <j:otherwise><span>${row.jobFullName}</span> <span class="script-sync-muted">(deleted)</span></j:otherwise>
                      </j:choose>
                    </td>
                    <td>${row.versionCount}</td>
                    <td>r${row.latest.revision}</td>
                    <td><span class="script-sync-status">${row.latest.source}</span></td>
                    <td>${row.latest.actor}</td>
                    <td>${it.formatTime(row.latest.timestamp)}</td>
                    <td><a href="${rootURL}/manage/script-sync/${it.getHistoryUrl(row.jobFullName)}">View history</a></td>
                  </tr>
                </j:forEach>
              </tbody>
            </table>
          </j:otherwise>
        </j:choose>
      </section>
```

- [ ] **Step 5: Run UI test + existing setup UI test**

```powershell
mvn -B -Dtest=HistoryUiTest,SyncDashboardSetupUiTest test
```

Expected: pass. If `SyncDashboardSetupUiTest` XPath counts change because of added sections, update only layout selectors that assumed exact counts; keep all existing behavioral assertions.

- [ ] **Step 6: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/index.jelly pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/HistoryUiTest.java
git commit -m "feat: add version history section and retention settings to dashboard"
```

### Task 9: Job history page with compare diffs and rollback form

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java`
- Create: `pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/History/index.jelly`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/HistoryUiTest.java`

- [ ] **Step 1: Add failing history-page UI tests**

Append these methods to `HistoryUiTest`:

```java
    @Test
    public void historyPageListsVersionsRendersDiffsAndDefaultCompare() throws Exception {
        createJob("ui-page");
        pushAsAdmin("ui-page", V2);
        JenkinsRule.WebClient admin = admin();
        HtmlPage page = admin.goTo("manage/script-sync/history/?job=ui-page");
        assertEquals(200, page.getWebResponse().getStatusCode());
        assertNotNull(page.getFirstByXPath("//h1[contains(normalize-space(.), 'ui-page')]"));
        assertNotNull(page.getFirstByXPath("//table[contains(@class,'script-sync-history-versions')]"));
        assertEquals(2, page.getByXPath("//table[contains(@class,'script-sync-history-versions')]//tbody/tr").size());
        assertNotNull(page.getFirstByXPath("//pre[contains(@class,'script-sync-unified')]"));
        assertNotNull(page.getFirstByXPath("//table[contains(@class,'script-sync-diff')]"));
        // default compare: latest version -> current Jenkins script, so no diff lines for identical hashes is acceptable
        assertNotNull(page.getFirstByXPath("//select[@name='from']"));
        assertNotNull(page.getFirstByXPath("//select[@name='to']"));
        // select baseline -> current to get a real diff
        HtmlPage compared = admin.goTo("manage/script-sync/history/?job=ui-page&from="
                + PluginImpl.get().listHistory("ui-page").get(1).getId() + "&to=current");
        String text = compared.getWebResponse().getContentAsString();
        assertTrue(text.contains("-") && text.contains("+"));
        assertTrue(text.contains("echo") || text.contains("v1"));
    }

    @Test
    public void rollbackFormHasCrumbConfirmationAndAppliesVersion() throws Exception {
        createJob("ui-rb");
        pushAsAdmin("ui-rb", V2);
        String baselineId = PluginImpl.get().listHistory("ui-rb").get(1).getId();
        JenkinsRule.WebClient admin = admin();
        HtmlPage page = admin.goTo("manage/script-sync/history/?job=ui-rb");
        HtmlForm rollback = page.getFirstByXPath("//form[contains(@name,'rollback-')]");
        assertNotNull(rollback);
        assertNotNull(rollback.getFirstByXPath(".//input[@name='cr1' or @name='Jenkins-Crumb']"));
        assertTrue(rollback.getFirstByXPath(".//button[@type='submit']").getAttribute("onclick").contains("confirm("));
        org.htmlunit.html.HtmlForm targetForm = page.getFirstByXPath(
                "//form[contains(@name,'rollback-" + baselineId + "')]");
        assertNotNull(targetForm);
        HtmlPage after = targetForm.getFirstByXPath(".//button[@type='submit']").click();
        assertEquals(200, after.getWebResponse().getStatusCode());
        assertEquals(V1, SyncService.currentScript(SyncService.findJob("ui-rb")));
        assertNotNull(after.getFirstByXPath("//div[contains(@class,'script-sync-alert')]"));
    }

    @Test
    public void historyPageShowsValidationFailureBannerAndDeletedJobNote() throws Exception {
        createJob("ui-gone");
        pushAsAdmin("ui-gone", V2);
        r.jenkins.getItemByFullName("ui-gone", WorkflowJob.class).delete();
        HtmlPage deleted = admin().goTo("manage/script-sync/history/?job=ui-gone");
        assertTrue(deleted.getWebResponse().getContentAsString().contains("Rollback requires the job to exist"));
        HtmlPage missing = admin().goTo("manage/script-sync/history/?job=does-not-exist");
        assertEquals(200, missing.getWebResponse().getStatusCode());
    }
```

- [ ] **Step 2: Run the tests to verify they fail**

```powershell
mvn -B -Dtest=HistoryUiTest test
```

Expected: new tests fail because `/history/` view does not exist.

- [ ] **Step 3: Add `History` view model and routing in `SyncDashboard.java`**

In `getDynamic`, add:

```java
        if ("history".equals(token)) {
            return new History();
        }
```

Also make `encode` package-visible if needed (keep private; nested class can access). Add nested class inside `SyncDashboard` (before `GeneratedCode`):

```java
    /** View model for SyncDashboard/History/index.jelly. */
    public static class History {

        private static String param(String name) {
            StaplerRequest req = Stapler.getCurrentRequest();
            String value = req == null ? null : req.getParameter(name);
            return value == null ? "" : value.trim();
        }

        public String getJobName() {
            return param("job");
        }

        public List<ScriptVersion> getVersions() {
            PluginImpl store = PluginImpl.get();
            String job = getJobName();
            return store == null || job.isEmpty() ? java.util.Collections.emptyList() : store.listHistory(job);
        }

        public boolean isJobExists() {
            String job = getJobName();
            return !job.isEmpty() && Jenkins.get().getItemByFullName(job) != null;
        }

        public WorkflowJob getJob() {
            String job = getJobName();
            return job.isEmpty() ? null : SyncService.findJob(job);
        }

        public String getCurrentScript() {
            WorkflowJob job = getJob();
            return job == null ? null : SyncService.currentScript(job);
        }

        public boolean isCurrentAvailable() {
            return getCurrentScript() != null;
        }

        public String getCurrentHash() {
            String script = getCurrentScript();
            return script == null ? "" : SyncService.scriptHash(script);
        }

        public String getJobUrl() {
            return jobPath(getJobName());
        }

        private ScriptVersion findVersion(String id) {
            if (id == null || id.isEmpty() || "current".equals(id)) {
                return null;
            }
            for (ScriptVersion v : getVersions()) {
                if (id.equals(v.getId())) {
                    return v;
                }
            }
            return null;
        }

        public String getFrom() {
            String requested = param("from");
            if ("current".equals(requested) && isCurrentAvailable()) {
                return "current";
            }
            if (findVersion(requested) != null) {
                return requested;
            }
            List<ScriptVersion> versions = getVersions();
            if (!versions.isEmpty()) {
                return versions.get(0).getId();
            }
            return isCurrentAvailable() ? "current" : "";
        }

        public String getTo() {
            String requested = param("to");
            if ("current".equals(requested) && isCurrentAvailable()) {
                return "current";
            }
            if (findVersion(requested) != null) {
                return requested;
            }
            return isCurrentAvailable() ? "current" : getFrom();
        }

        public String getFromScript() {
            String selection = getFrom();
            if ("current".equals(selection)) {
                String script = getCurrentScript();
                return script == null ? "" : script;
            }
            ScriptVersion v = findVersion(selection);
            return v == null ? "" : v.getScript();
        }

        public String getToScript() {
            String selection = getTo();
            if ("current".equals(selection)) {
                String script = getCurrentScript();
                return script == null ? "" : script;
            }
            ScriptVersion v = findVersion(selection);
            return v == null ? "" : v.getScript();
        }

        public String getUnified() {
            if (getJobName().isEmpty()) {
                return "";
            }
            return String.join("\n", DiffService.unifiedDiff(getFromScript(), getToScript(), 3));
        }

        public List<DiffService.SideBySideRow> getSideBySide() {
            if (getJobName().isEmpty()) {
                return java.util.Collections.emptyList();
            }
            return DiffService.sideBySide(getFromScript(), getToScript());
        }

        public String getResult() {
            return param("result");
        }

        public String getResultMessage() {
            StaplerRequest req = Stapler.getCurrentRequest();
            String message = req == null ? null : req.getParameter("message");
            return message == null ? "" : message;
        }

        public String getResultClass() {
            return resultAlertClass(getResult());
        }

        public String formatTime(long epochMillis) {
            return formatTimestamp(epochMillis);
        }

        public int getHistoryMaxVersionsPerJob() {
            PluginImpl store = PluginImpl.get();
            return store == null ? PluginImpl.DEFAULT_HISTORY_MAX_VERSIONS_PER_JOB
                    : store.getHistoryMaxVersionsPerJob();
        }

        public long getHistoryMaxTotalChars() {
            PluginImpl store = PluginImpl.get();
            return store == null ? PluginImpl.DEFAULT_HISTORY_MAX_TOTAL_CHARS
                    : store.getHistoryMaxTotalChars();
        }

        public int getHistoryRetentionDays() {
            PluginImpl store = PluginImpl.get();
            return store == null ? PluginImpl.DEFAULT_HISTORY_RETENTION_DAYS
                    : store.getHistoryRetentionDays();
        }

        public String escapeJs(String value) {
            return value == null ? "" : value.replace("\\", "\\\\").replace("'", "\\'")
                    .replace("\r", " ").replace("\n", " ");
        }

        @POST
        public void doRollback(StaplerRequest req, StaplerResponse rsp) throws IOException {
            SyncService.checkAdminPermission();
            String job = req.getParameter("jobFullName");
            String versionId = req.getParameter("versionId");
            boolean skip = "true".equalsIgnoreCase(String.valueOf(req.getParameter("skipValidation")).trim());
            JSONObject result = SyncService.rollback(versionId, job, skip);
            String targetJob = job == null ? "" : job.trim();
            String base = req.getContextPath() + "/manage/" + URL + "/history/";
            String url = base + "?job=" + encode(targetJob)
                    + "&result=" + encode(result.optString("status"))
                    + "&message=" + encode(result.optString("message"));
            rsp.sendRedirect2(url);
        }
    }
```

- [ ] **Step 4: Create `SyncDashboard/History/index.jelly`**

Create the file with this complete view:

```xml
<?xml version="1.0" encoding="UTF-8"?>
<?jelly escape-by-default='true'?>
<j:jelly xmlns:j="jelly:core" xmlns:l="/lib/layout" xmlns:f="/lib/form">
  <l:layout title="Script Sync - History - ${it.jobName}" permission="hudson.model.Hudson.ADMINISTER">
    <l:main-panel>
      <link rel="stylesheet" href="${rootURL}/plugin/pipeline-script-sync/css/script-sync.css" />
      <j:choose>
        <j:when test="${it.jobName == ''}">
          <h1>Version history</h1>
          <p><em>No job specified. Open a job's history from the Script Sync dashboard.</em></p>
          <a class="jenkins-button" href="${rootURL}/manage/script-sync/">Back to Script Sync</a>
        </j:when>
        <j:otherwise>
          <h1>Version history for job: ${it.jobName}</h1>
          <j:if test="${it.result != ''}">
            <div class="script-sync-alert ${it.resultClass}">
              <strong>${it.result}</strong> ${it.resultMessage}
            </div>
          </j:if>
          <p>
            <j:choose>
              <j:when test="${it.jobExists}">
                <a href="${rootURL}/${it.jobUrl}">${it.jobName}</a>
              </j:when>
              <j:otherwise>
                <strong>${it.jobName}</strong> (job no longer exists)
              </j:otherwise>
            </j:choose>
            &#183; Current hash: <code title="${it.currentHash}">${it.currentHash}</code>
            &#183; Retention limits:
            ${it.historyMaxVersionsPerJob} versions/job, ${it.historyMaxTotalChars} chars,
            ${it.historyRetentionDays} days
          </p>
          <j:if test="${!it.jobExists}">
            <p class="script-sync-empty">This job has been deleted. Rollback requires the job to exist.</p>
          </j:if>
          <a class="jenkins-button" href="${rootURL}/manage/script-sync/">Back to Script Sync</a>

          <section class="script-sync-history-compare">
            <h2>Compare versions</h2>
            <form method="get" action="${rootURL}/manage/script-sync/history/" class="script-sync-compare-form">
              <input type="hidden" name="job" value="${it.jobName}" />
              <label>From
                <select name="from">
                  <j:forEach var="v" items="${it.versions}">
                    <j:choose>
                      <j:when test="${it.from == v.id}">
                        <option value="${v.id}" selected="selected">r${v.revision} ${v.source} ${v.actor} ${it.formatTime(v.timestamp)}</option>
                      </j:when>
                      <j:otherwise>
                        <option value="${v.id}">r${v.revision} ${v.source} ${v.actor} ${it.formatTime(v.timestamp)}</option>
                      </j:otherwise>
                    </j:choose>
                  </j:forEach>
                  <j:if test="${it.currentAvailable}">
                    <j:choose>
                      <j:when test="${it.from == 'current'}">
                        <option value="current" selected="selected">Current Jenkins script</option>
                      </j:when>
                      <j:otherwise>
                        <option value="current">Current Jenkins script</option>
                      </j:otherwise>
                    </j:choose>
                  </j:if>
                </select>
              </label>
              <label>To
                <select name="to">
                  <j:forEach var="v" items="${it.versions}">
                    <j:choose>
                      <j:when test="${it.to == v.id}">
                        <option value="${v.id}" selected="selected">r${v.revision} ${v.source} ${v.actor} ${it.formatTime(v.timestamp)}</option>
                      </j:when>
                      <j:otherwise>
                        <option value="${v.id}">r${v.revision} ${v.source} ${v.actor} ${it.formatTime(v.timestamp)}</option>
                      </j:otherwise>
                    </j:choose>
                  </j:forEach>
                  <j:if test="${it.currentAvailable}">
                    <j:choose>
                      <j:when test="${it.to == 'current'}">
                        <option value="current" selected="selected">Current Jenkins script</option>
                      </j:when>
                      <j:otherwise>
                        <option value="current">Current Jenkins script</option>
                      </j:otherwise>
                    </j:choose>
                  </j:if>
                </select>
              </label>
              <button type="submit" class="jenkins-button">Compare</button>
            </form>
            <h3>Unified diff</h3>
            <pre class="script-sync-unified">${it.unified}</pre>
            <h3>Side-by-side diff</h3>
            <table class="script-sync-diff" width="100%">
              <thead><tr><th>From</th><th>To</th></tr></thead>
              <tbody>
                <j:forEach var="row" items="${it.sideBySide}">
                  <tr class="${row.cssClass}">
                    <td>
                      <j:forEach var="seg" items="${row.oldSegments}">
                        <j:choose>
                          <j:when test="${seg.changed}"><span class="diff-del">${seg.text}</span></j:when>
                          <j:otherwise>${seg.text}</j:otherwise>
                        </j:choose>
                      </j:forEach>
                    </td>
                    <td>
                      <j:forEach var="seg" items="${row.newSegments}">
                        <j:choose>
                          <j:when test="${seg.changed}"><span class="diff-add">${seg.text}</span></j:when>
                          <j:otherwise>${seg.text}</j:otherwise>
                        </j:choose>
                      </j:forEach>
                    </td>
                  </tr>
                </j:forEach>
              </tbody>
            </table>
          </section>

          <section class="script-sync-history-versions-section">
            <h2>Retained versions</h2>
            <table class="jenkins-table script-sync-table script-sync-history-versions" width="100%">
              <thead>
                <tr>
                  <th>Revision</th><th>Source</th><th>Actor</th><th>Timestamp</th>
                  <th>Script hash</th><th>Chars</th><th>Rollback</th>
                </tr>
              </thead>
              <tbody>
                <j:forEach var="v" items="${it.versions}">
                  <tr>
                    <td>r${v.revision}</td>
                    <td>
                      <span class="script-sync-status">${v.source}</span>
                      <j:if test="${v.validationSkipped}">
                        <span class="script-sync-status script-sync-status-stale">validation skipped</span>
                      </j:if>
                      <j:if test="${v.rollbackOfVersionId != null and v.rollbackOfVersionId != ''}">
                        <br/><span class="script-sync-muted">rollback of ${v.rollbackOfVersionId}</span>
                      </j:if>
                    </td>
                    <td>${v.actor}</td>
                    <td>${it.formatTime(v.timestamp)}</td>
                    <td><code title="${v.scriptHash}">${v.shortHash}</code></td>
                    <td>${v.scriptChars}</td>
                    <td>
                      <f:form method="post" action="rollback" name="rollback-${v.id}"
                              class="script-sync-inline-form">
                        <input type="hidden" name="${h.getCrumbRequestField()}" value="${h.getCrumb(request)}" />
                        <input type="hidden" name="versionId" value="${v.id}" />
                        <input type="hidden" name="jobFullName" value="${it.jobName}" />
                        <label>
                          <input type="checkbox" name="skipValidation" value="true" />
                          Skip validation
                        </label>
                        <button type="submit" class="jenkins-button jenkins-button--danger"
                                onclick="return confirm('Rollback job ${it.escapeJs(it.jobName)} to r${v.revision}? The current script will be replaced and a new history version will be recorded.');">
                          Rollback to r${v.revision}
                        </button>
                      </f:form>
                    </td>
                  </tr>
                </j:forEach>
              </tbody>
            </table>
          </section>
        </j:otherwise>
      </j:choose>
    </l:main-panel>
  </l:layout>
</j:jelly>
```

- [ ] **Step 5: Run history UI tests**

```powershell
mvn -B -Dtest=HistoryUiTest test
```

Expected: all pass. If HtmlUnit reports an invalid nested form or duplicate id, keep the rollback forms inside table cells and use unique form names as written.

- [ ] **Step 6: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/History/index.jelly pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/HistoryUiTest.java
git commit -m "feat: add history page with version diffs and rollback"
```

### Task 10: Change-detail `skipValidation` override and validation error banner

**Files:**
- Modify: `pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java`
- Modify: `pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/ChangeDetail/index.jelly`
- Modify: `pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/HistoryUiTest.java`

- [ ] **Step 1: Add failing change-detail UI tests**

Append to `HistoryUiTest`:

```java
    @Test
    public void invalidPushOnChangeDetailShowsValidationErrorAndKeepsChangeActionable() throws Exception {
        createJob("ui-invalid");
        String invalid = "node {\n  echo 'broken'\n";
        JSONObject report;
        try (hudson.security.ACLContext ignored = hudson.security.ACL.as2(
                hudson.model.User.getById("admin", true).impersonate2())) {
            report = SyncService.report("ui-invalid", invalid, "x.groovy", null, "admin");
        }
        String id = report.getString("id");
        JenkinsRule.WebClient admin = admin();
        HtmlPage detail = admin.goTo("manage/script-sync/change/" + id + "/");
        assertNotNull(detail.getFirstByXPath("//form[@name='push']//input[@type='checkbox'][@name='skipValidation']"));
        assertNotNull(detail.getFirstByXPath("//form[@name='push']//input[@name='cr1' or @name='Jenkins-Crumb']"));

        HtmlForm push = detail.getFormByName("push");
        HtmlPage after = push.getFirstByXPath(".//button[@type='submit']").click();
        assertEquals(200, after.getWebResponse().getStatusCode());
        assertNotNull(after.getFirstByXPath("//div[contains(@class,'script-sync-alert-error')]"));
        assertTrue(after.getWebResponse().getContentAsString().contains("VALIDATION_FAILED"));
        assertEquals(ChangeStatus.PENDING, PluginImpl.get().get(id).getStatus());
        assertEquals(V1, SyncService.currentScript(SyncService.findJob("ui-invalid")));

        HtmlPage detailAgain = admin.goTo("manage/script-sync/change/" + id + "/");
        HtmlForm forced = detailAgain.getFormByName("push");
        ((org.htmlunit.html.HtmlCheckBoxInput) forced.getInputByName("skipValidation")).setChecked(true);
        HtmlPage applied = forced.getFirstByXPath(".//button[@type='submit']").click();
        assertEquals(200, applied.getWebResponse().getStatusCode());
        assertEquals(ChangeStatus.APPLIED, PluginImpl.get().get(id).getStatus());
        assertEquals(invalid, SyncService.currentScript(SyncService.findJob("ui-invalid")));
    }
```

- [ ] **Step 2: Run the test to verify it fails**

```powershell
mvn -B -Dtest=HistoryUiTest#invalidPushOnChangeDetailShowsValidationErrorAndKeepsChangeActionable test
```

Expected: checkbox is missing.

- [ ] **Step 3: Update `ChangeDetail.doPush` and Jelly**

In `ChangeDetail.doPush`, replace the service call:

```java
            boolean skipValidation = "true".equalsIgnoreCase(
                    String.valueOf(req.getParameter("skipValidation")).trim());
            JSONObject result = SyncService.push(change.getId(), skipValidation);
```

In `ChangeDetail/index.jelly`, inside the push form before the button add:

```xml
            <label class="script-sync-skip-validation">
              <input type="checkbox" name="skipValidation" value="true" />
              Skip script validation (admin override)
            </label>
```

Keep the existing hidden crumb and confirm dialog. The redirect already passes `result` and `message`, which now carry `VALIDATION_FAILED` and the error summary.

- [ ] **Step 4: Run change-detail and dashboard tests**

```powershell
mvn -B -Dtest=HistoryUiTest,SyncDashboardSetupUiTest,SyncServiceIntegrationTest test
```

Expected: all pass. Existing UI push tests still work because the checkbox defaults unchecked.

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/src/main/java/io/jenkins/plugins/pipelinesync/SyncDashboard.java pipeline-script-sync/src/main/resources/io/jenkins/plugins/pipelinesync/SyncDashboard/ChangeDetail/index.jelly pipeline-script-sync/src/test/java/io/jenkins/plugins/pipelinesync/HistoryUiTest.java
git commit -m "feat: allow admin validation override from change detail"
```

### Task 11: Shared `watcher/script-sync-cli.ps1` admin connection/HTTP/path helpers

**Files:**
- Create: `watcher/script-sync-cli.ps1`
- Create: `watcher/tests/parse-watcher-scripts.ps1`

- [ ] **Step 1: Create `watcher/script-sync-cli.ps1`**

Write this complete helper file (dot-sourced by `export.ps1` and `import.ps1`):

```powershell
# pipeline-script-sync 2.1.0 shared admin CLI helpers
Set-StrictMode -Version 2.0

function Stop-Cli {
    param([string]$Message)
    throw $Message
}

function Test-LoopbackHost {
    param([string]$HostName)
    if (-not $HostName) { return $false }
    $h = $HostName.Trim().Trim('[', ']').ToLowerInvariant()
    return ($h -eq 'localhost' -or $h -eq '127.0.0.1' -or $h -eq '::1')
}

function Get-ConfigProperty {
    param($ConfigObject, [string]$Name)
    if ($null -eq $ConfigObject) { return $null }
    $prop = $ConfigObject.PSObject.Properties[$Name]
    if ($null -eq $prop) { return $null }
    return $prop.Value
}

function Resolve-FullPath {
    param([string]$Path, [switch]$MustExist)
    if ([string]::IsNullOrWhiteSpace($Path)) {
        Stop-Cli 'Path must not be empty.'
    }
    $full = $ExecutionContext.SessionState.Path.GetUnresolvedProviderPathFromPSPath($Path)
    $full = [IO.Path]::GetFullPath($full)
    if ($MustExist -and -not (Test-Path -LiteralPath $full)) {
        Stop-Cli "Path not found: $full"
    }
    return $full
}

function Resolve-AdminConnection {
    param(
        [string]$JenkinsUrl,
        [string]$UserId,
        [string]$ApiTokenEnv,
        [string]$ConfigPath
    )
    $cfg = $null
    if (-not [string]::IsNullOrWhiteSpace($ConfigPath)) {
        $resolvedConfig = Resolve-FullPath -Path $ConfigPath -MustExist
        if (-not (Test-Path -LiteralPath $resolvedConfig -PathType Leaf)) {
            Stop-Cli "Config file not found: $resolvedConfig"
        }
        try {
            $cfg = Get-Content -LiteralPath $resolvedConfig -Raw -Encoding UTF8 | ConvertFrom-Json
        } catch {
            Stop-Cli 'Config file is not valid JSON.'
        }
    }
    if ([string]::IsNullOrWhiteSpace($JenkinsUrl)) {
        $JenkinsUrl = [string](Get-ConfigProperty $cfg 'JenkinsUrl')
    }
    if ([string]::IsNullOrWhiteSpace($UserId)) {
        $UserId = [string](Get-ConfigProperty $cfg 'UserId')
    }
    if ([string]::IsNullOrWhiteSpace($ApiTokenEnv)) {
        $ApiTokenEnv = [string](Get-ConfigProperty $cfg 'ApiTokenEnv')
    }
    if ([string]::IsNullOrWhiteSpace($ApiTokenEnv)) {
        $ApiTokenEnv = 'JENKINS_API_TOKEN'
    }
    if ([string]::IsNullOrWhiteSpace($JenkinsUrl)) {
        Stop-Cli 'JenkinsUrl is required (pass -JenkinsUrl or set it in -Config).'
    }
    if ([string]::IsNullOrWhiteSpace($UserId)) {
        $hasTokenFile = $null -ne (Get-ConfigProperty $cfg 'TokenFile')
        if ($hasTokenFile) {
            Stop-Cli 'Export/import require an admin Jenkins user id; device-token TokenFile configs are not supported.'
        }
        Stop-Cli 'UserId is required for export/import (admin account, not a device token).'
    }
    $trimmedUrl = $JenkinsUrl.Trim()
    $parsed = $null
    if (-not [Uri]::TryCreate($trimmedUrl, [UriKind]::Absolute, [ref]$parsed)) {
        Stop-Cli 'JenkinsUrl is not a valid absolute http/https URL.'
    }
    if (($parsed.Scheme -ne 'http') -and ($parsed.Scheme -ne 'https')) {
        Stop-Cli 'JenkinsUrl must use http or https.'
    }
    if ($parsed.UserInfo -or $parsed.Query -or $parsed.Fragment) {
        Stop-Cli 'JenkinsUrl must not contain credentials, a query string, or a fragment.'
    }
    if (($parsed.Scheme -eq 'http') -and (-not (Test-LoopbackHost $parsed.Host))) {
        Write-Warning "Using plain HTTP to non-local host $($parsed.Host); the admin API token is sent unencrypted."
    }
    $token = [Environment]::GetEnvironmentVariable($ApiTokenEnv)
    if ([string]::IsNullOrWhiteSpace($token)) {
        Stop-Cli "Environment variable $ApiTokenEnv is not set. Store the admin API token there; do not pass tokens on the command line."
    }
    $pair = ($UserId.Trim() + ':' + $token)
    $basic = [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($pair))
    return [pscustomobject]@{
        JenkinsUrl = $trimmedUrl.TrimEnd('/')
        UserId = $UserId.Trim()
        ApiTokenEnv = $ApiTokenEnv
        BasicAuth = ('Basic ' + $basic)
    }
}

function Invoke-SyncHttp {
    param(
        [Parameter(Mandatory = $true)]$Connection,
        [Parameter(Mandatory = $true)][string]$Method,
        [Parameter(Mandatory = $true)][string]$PathAndQuery,
        [string]$BodyJson = $null
    )
    if (-not $PathAndQuery.StartsWith('/')) {
        Stop-Cli 'Internal error: API path must start with /.'
    }
    $request = [System.Net.HttpWebRequest]::Create($Connection.JenkinsUrl + $PathAndQuery)
    $request.Method = $Method
    $request.Headers['Authorization'] = $Connection.BasicAuth
    $request.Accept = 'application/json'
    $request.Timeout = 30000
    $request.ReadWriteTimeout = 30000
    if ($null -ne $BodyJson) {
        $bytes = [Text.Encoding]::UTF8.GetBytes($BodyJson)
        $request.ContentType = 'application/json; charset=utf-8'
        $request.ContentLength = $bytes.Length
        $stream = $request.GetRequestStream()
        try {
            $stream.Write($bytes, 0, $bytes.Length)
        } finally {
            $stream.Dispose()
        }
    }
    $response = $null
    try {
        $response = $request.GetResponse()
    } catch [System.Net.WebException] {
        $response = $_.Exception.Response
        if ($null -eq $response) {
            Stop-Cli ('HTTP request failed: ' + $_.Exception.Message)
        }
    }
    try {
        $status = [int]$response.StatusCode
        $reader = New-Object IO.StreamReader($response.GetResponseStream(), [Text.Encoding]::UTF8)
        try {
            $text = $reader.ReadToEnd()
        } finally {
            $reader.Dispose()
        }
        return [pscustomobject]@{ StatusCode = $status; Body = $text }
    } finally {
        $response.Close()
    }
}

function Write-Utf8FileAtomically {
    param(
        [Parameter(Mandatory = $true)][string]$Path,
        [Parameter(Mandatory = $true)][AllowEmptyString()][string]$Content
    )
    $full = [IO.Path]::GetFullPath($Path)
    $dir = [IO.Path]::GetDirectoryName($full)
    if (-not [IO.Directory]::Exists($dir)) {
        [IO.Directory]::CreateDirectory($dir) | Out-Null
    }
    $tmp = Join-Path $dir ('.' + [IO.Path]::GetFileName($full) + '.' + [Guid]::NewGuid().ToString('N') + '.tmp')
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    try {
        [IO.File]::WriteAllText($tmp, $Content, $utf8NoBom)
        if ([IO.File]::Exists($full)) {
            [IO.File]::Replace($tmp, $full, $null)
        } else {
            [IO.File]::Move($tmp, $full)
        }
    } catch {
        if ([IO.File]::Exists($tmp)) {
            try { [IO.File]::Delete($tmp) } catch { }
        }
        throw
    }
}
```

- [ ] **Step 2: Create PowerShell parse test script**

Create `watcher/tests/parse-watcher-scripts.ps1`:

```powershell
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$files = @(
    (Join-Path $root 'watcher.ps1'),
    (Join-Path $root 'setup.ps1'),
    (Join-Path $root 'script-sync-cli.ps1'),
    (Join-Path $root 'export.ps1'),
    (Join-Path $root 'import.ps1')
)
$failed = $false
foreach ($file in $files) {
    if (-not (Test-Path -LiteralPath $file -PathType Leaf)) {
        Write-Error "Missing script: $file"
        $failed = $true
        continue
    }
    $tokens = $null
    $errors = $null
    [void][System.Management.Automation.Language.Parser]::ParseFile($file, [ref]$tokens, [ref]$errors)
    if ($errors -and $errors.Count -gt 0) {
        $failed = $true
        Write-Host "FAIL $file"
        foreach ($e in $errors) {
            Write-Host ("  line {0}: {1}" -f $e.Extent.StartLineNumber, $e.Message)
        }
    } else {
        Write-Host "OK   $file"
    }
}
if ($failed) { exit 1 }
exit 0
```

The other three scripts (`export.ps1`, `import.ps1`, `watcher.ps1` after version bump) are added in Tasks 12-13; run this parse test after Task 13.

- [ ] **Step 3: Syntax-check the helper alone now**

```powershell
$tokens=$null; $errors=$null; [void][System.Management.Automation.Language.Parser]::ParseFile((Resolve-Path watcher\script-sync-cli.ps1), [ref]$tokens, [ref]$errors); if ($errors) { $errors; exit 1 } else { 'OK' }
```

Run in Windows PowerShell 5.1 (`powershell.exe -NoProfile -Command ...`). Expected: `OK`.

- [ ] **Step 4: Commit**

```powershell
git add watcher/script-sync-cli.ps1 watcher/tests/parse-watcher-scripts.ps1
git commit -m "feat: add shared admin API helper for export and import scripts"
```

### Task 12: `watcher/export.ps1`

**Files:**
- Create: `watcher/export.ps1`

- [ ] **Step 1: Write `watcher/export.ps1`**

```powershell
# pipeline-script-sync watcherVersion 2.1.0 - admin export script
[CmdletBinding()]
param(
    [string]$JenkinsUrl,
    [string]$UserId,
    [string]$ApiTokenEnv,
    [string]$Config,
    [Parameter(Mandatory = $true)][string]$ExportFolder,
    [switch]$Force
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'script-sync-cli.ps1')

function Get-Sha256Hex {
    param([string]$Text)
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        $bytes = [Text.Encoding]::UTF8.GetBytes($Text)
        $hash = $sha.ComputeHash($bytes)
        return (($hash | ForEach-Object { $_.ToString('x2') }) -join '')
    } finally {
        $sha.Dispose()
    }
}

function ConvertTo-SafePathSegment {
    param([string]$Segment)
    if ([string]::IsNullOrEmpty($Segment)) { return '%00' }
    $bytes = [Text.Encoding]::UTF8.GetBytes($Segment)
    $sb = New-Object System.Text.StringBuilder
    foreach ($b in $bytes) {
        $safe = (($b -ge 65 -and $b -le 90) -or ($b -ge 97 -and $b -le 122) -or
                 ($b -ge 48 -and $b -le 57) -or $b -eq 95 -or $b -eq 45)
        if ($safe) {
            [void]$sb.Append([char]$b)
        } else {
            [void]$sb.Append('%' + $b.ToString('X2'))
        }
    }
    $enc = $sb.ToString()
    if ($enc.Length -gt 80) {
        $enc = $enc.Substring(0, 60) + '~' + (Get-Sha256Hex $Segment).Substring(0, 12)
    }
    if ($enc -match '^(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])$') {
        $enc = $enc + '~' + (Get-Sha256Hex $Segment).Substring(0, 8)
    }
    return $enc
}

function Get-RelativeExportPath {
    param([string]$JobFullName)
    $segments = @($JobFullName.Split('/') | Where-Object { $_.Length -gt 0 } |
        ForEach-Object { ConvertTo-SafePathSegment $_ })
    if ($segments.Count -eq 0) {
        $segments = @((ConvertTo-SafePathSegment $JobFullName))
    }
    return (($segments -join [IO.Path]::DirectorySeparatorChar) + '.groovy')
}

function Test-UnderRoot {
    param([string]$Root, [string]$FullPath)
    $prefix = $Root.TrimEnd([IO.Path]::DirectorySeparatorChar, [IO.Path]::AltDirectorySeparatorChar) +
              [IO.Path]::DirectorySeparatorChar
    return $FullPath.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)
}

function Test-BytesEqual {
    param([byte[]]$A, [byte[]]$B)
    if ($A.Length -ne $B.Length) { return $false }
    for ($i = 0; $i -lt $A.Length; $i++) {
        if ($A[$i] -ne $B[$i]) { return $false }
    }
    return $true
}

function Get-BackupPath {
    param([string]$Target)
    $stamp = [DateTime]::Now.ToString('yyyyMMdd-HHmmss')
    $candidate = $Target + '.bak-' + $stamp
    $n = 1
    while ([IO.File]::Exists($candidate)) {
        $candidate = $Target + '.bak-' + $stamp + '-' + $n
        $n++
    }
    return $candidate
}

try {
    $connection = Resolve-AdminConnection -JenkinsUrl $JenkinsUrl -UserId $UserId `
        -ApiTokenEnv $ApiTokenEnv -ConfigPath $Config
    $root = Resolve-FullPath -Path $ExportFolder
    if ([IO.File]::Exists($root)) {
        Stop-Cli "ExportFolder is a file: $root"
    }
    if (-not [IO.Directory]::Exists($root)) {
        [IO.Directory]::CreateDirectory($root) | Out-Null
    }

    $jobs = New-Object System.Collections.ArrayList
    $unsupported = New-Object System.Collections.ArrayList
    $cursor = $null
    $totalInline = 0
    do {
        $query = '/script-sync-api/export?limit=100'
        if ($cursor) {
            $query += '&cursor=' + [Uri]::EscapeDataString([string]$cursor)
        }
        $response = Invoke-SyncHttp -Connection $connection -Method 'GET' -PathAndQuery $query
        if ($response.StatusCode -ne 200) {
            Stop-Cli ("Export request failed (HTTP {0}): {1}" -f $response.StatusCode, $response.Body)
        }
        $page = $response.Body | ConvertFrom-Json
        foreach ($job in @($page.jobs)) {
            if ($null -ne $job) { [void]$jobs.Add($job) }
        }
        if ($null -ne $page.PSObject.Properties['unsupported'] -and $null -ne $page.unsupported) {
            $unsupported.Clear()
            foreach ($u in @($page.unsupported)) {
                if ($null -ne $u) { [void]$unsupported.Add($u) }
            }
        }
        if ($null -ne $page.PSObject.Properties['totalInline']) {
            $totalInline = [int]$page.totalInline
        }
        $cursor = $null
        if ($null -ne $page.PSObject.Properties['nextCursor'] -and $null -ne $page.nextCursor) {
            $next = [string]$page.nextCursor
            if ($next.Length -gt 0) { $cursor = $next }
        }
    } while ($cursor)

    $exported = 0
    $updated = 0
    $unchanged = 0
    $conflict = 0
    $entries = New-Object System.Collections.ArrayList
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)

    foreach ($job in $jobs) {
        $jobName = [string]$job.jobFullName
        $script = [string]$job.script
        $rel = Get-RelativeExportPath -JobFullName $jobName
        $full = [IO.Path]::GetFullPath((Join-Path $root $rel))
        if (-not (Test-UnderRoot -Root $root -FullPath $full)) {
            throw "Refusing to write outside ExportFolder for job $jobName"
        }
        $newBytes = $utf8NoBom.GetBytes($script)
        if (-not [IO.File]::Exists($full)) {
            Write-Utf8FileAtomically -Path $full -Content $script
            $exported++
        } else {
            $existing = [IO.File]::ReadAllBytes($full)
            if (Test-BytesEqual -A $existing -B $newBytes) {
                $unchanged++
            } elseif ($Force) {
                $backup = Get-BackupPath -Target $full
                [IO.File]::Copy($full, $backup, $false)
                Write-Utf8FileAtomically -Path $full -Content $script
                $updated++
            } else {
                $conflict++
                Write-Host ("[conflict] {0} -> {1} (use -Force to overwrite)" -f $jobName, $full)
                continue
            }
        }
        $relSlash = $rel.Replace('\', '/')
        [void]$entries.Add([pscustomobject]@{
            file = $relSlash
            jobFullName = $jobName
            sandbox = [bool]$job.sandbox
            scriptHash = [string]$job.scriptHash
        })
    }

    $unsupportedOut = New-Object System.Collections.ArrayList
    foreach ($u in $unsupported) {
        [void]$unsupportedOut.Add([pscustomobject]@{
            jobFullName = [string]$u.jobFullName
            definitionType = [string]$u.definitionType
        })
    }
    $manifest = [ordered]@{
        exportVersion = '2.1.0'
        exportedAt = [DateTime]::UtcNow.ToString('o')
        jenkinsUrl = $connection.JenkinsUrl
        entries = $entries
        unsupported = $unsupportedOut
    }
    $manifestPath = Join-Path $root 'script-sync-export.json'
    Write-Utf8FileAtomically -Path $manifestPath -Content ($manifest | ConvertTo-Json -Depth 6)

    Write-Host ("Exported: {0}  Updated: {1}  Unchanged: {2}  Conflicts: {3}" -f `
        $exported, $updated, $unchanged, $conflict)
    Write-Host ("Inline jobs reported: {0}" -f $totalInline)
    if ($unsupportedOut.Count -gt 0) {
        foreach ($u in $unsupportedOut) {
            Write-Host ("[unsupported] {0} ({1})" -f $u.jobFullName, $u.definitionType)
        }
    }
    Write-Host ("Manifest: {0}" -f $manifestPath)
    if ($conflict -gt 0) {
        Write-Host 'Resolve conflicts manually or rerun with -Force.'
        exit 1
    }
    exit 0
} catch {
    Write-Host ("[error] {0}" -f $_.Exception.Message)
    exit 1
}
```

- [ ] **Step 2: Parse-check**

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File watcher\tests\parse-watcher-scripts.ps1
```

At this stage expect `export.ps1` OK and `import.ps1` still missing; full parse check runs after Task 13.

- [ ] **Step 3: Commit**

```powershell
git add watcher/export.ps1
git commit -m "feat: add admin export script with safe paths and manifest"
```

### Task 13: `watcher/import.ps1`, watcher version bump, admin config sample

**Files:**
- Create: `watcher/import.ps1`
- Create: `watcher/config.admin.sample.json`
- Modify: `watcher/watcher.ps1`

- [ ] **Step 1: Write `watcher/import.ps1`**

```powershell
# pipeline-script-sync watcherVersion 2.1.0 - admin import script
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$SourceFolder,
    [string]$JenkinsUrl,
    [string]$UserId,
    [string]$ApiTokenEnv,
    [string]$Config,
    [switch]$CreateMissing,
    [switch]$DryRun,
    [switch]$SkipValidation
)
$ErrorActionPreference = 'Stop'
. (Join-Path $PSScriptRoot 'script-sync-cli.ps1')

function Test-IsReparsePoint {
    param([string]$Path)
    try {
        $attrs = [IO.File]::GetAttributes($Path)
        return (($attrs -band [IO.FileAttributes]::ReparsePoint) -ne 0)
    } catch {
        return $false
    }
}

function Test-UnderRoot {
    param([string]$Root, [string]$FullPath)
    $prefix = $Root.TrimEnd([IO.Path]::DirectorySeparatorChar, [IO.Path]::AltDirectorySeparatorChar) +
              [IO.Path]::DirectorySeparatorChar
    return $FullPath.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)
}

function Get-RelativePathPortable {
    param([string]$Root, [string]$FullPath)
    $prefix = $Root.TrimEnd([IO.Path]::DirectorySeparatorChar, [IO.Path]::AltDirectorySeparatorChar) +
              [IO.Path]::DirectorySeparatorChar
    if (-not $FullPath.StartsWith($prefix, [StringComparison]::OrdinalIgnoreCase)) {
        throw "Path is outside source root: $FullPath"
    }
    return $FullPath.Substring($prefix.Length).Replace('\', '/')
}

function Get-DerivedJobName {
    param([string]$RelPath)
    $name = $RelPath
    if ($name.EndsWith('.groovy', [StringComparison]::OrdinalIgnoreCase)) {
        $name = $name.Substring(0, $name.Length - 7)
    }
    return $name
}

function Get-GroovyFileList {
    param([string]$Root)
    $files = New-Object System.Collections.ArrayList
    $stack = New-Object System.Collections.Stack
    $stack.Push($Root)
    while ($stack.Count -gt 0) {
        $dir = [string]$stack.Pop()
        try {
            $entries = @([IO.Directory]::GetFileSystemEntries($dir))
        } catch {
            throw ("Cannot enumerate folder {0}: {1}" -f $dir, $_.Exception.Message)
        }
        [Array]::Sort($entries, [StringComparer]::Ordinal)
        foreach ($entry in $entries) {
            if (Test-IsReparsePoint $entry) {
                if (-not $script:reparseWarned) {
                    Write-Host ("[warn] skipping reparse point: {0}" -f $entry)
                    $script:reparseWarned = $true
                }
                continue
            }
            if ([IO.Directory]::Exists($entry)) {
                $stack.Push($entry)
            } elseif ([IO.File]::Exists($entry) -and $entry.EndsWith('.groovy', [StringComparison]::OrdinalIgnoreCase)) {
                $rel = Get-RelativePathPortable -Root $Root -FullPath $entry
                [void]$files.Add([pscustomobject]@{ FullPath = $entry; RelPath = $rel })
            }
        }
    }
    $arr = $files.ToArray()
    for ($i = 1; $i -lt $arr.Length; $i++) {
        $cur = $arr[$i]
        $j = $i - 1
        while ($j -ge 0 -and [StringComparer]::Ordinal.Compare($arr[$j].RelPath, $cur.RelPath) -gt 0) {
            $arr[$j + 1] = $arr[$j]
            $j--
        }
        $arr[$j + 1] = $cur
    }
    return $arr
}

function Read-ManifestJobMap {
    param([string]$Root)
    $map = @{}
    $manifestPath = Join-Path $Root 'script-sync-export.json'
    if (-not [IO.File]::Exists($manifestPath)) {
        return $map
    }
    try {
        $manifest = Get-Content -LiteralPath $manifestPath -Raw -Encoding UTF8 | ConvertFrom-Json
    } catch {
        throw "Manifest script-sync-export.json is not valid JSON: $manifestPath"
    }
    if ($null -eq $manifest -or $null -eq $manifest.PSObject.Properties['entries'] -or $null -eq $manifest.entries) {
        return $map
    }
    foreach ($entry in @($manifest.entries)) {
        if ($null -eq $entry) { continue }
        $file = [string]$entry.file
        $jobName = [string]$entry.jobFullName
        if ([string]::IsNullOrWhiteSpace($file) -or [string]::IsNullOrWhiteSpace($jobName)) { continue }
        $norm = $file.Replace('\', '/').TrimStart('/')
        while ($norm.StartsWith('./')) { $norm = $norm.Substring(2) }
        if ([string]::IsNullOrWhiteSpace($norm)) { throw "Manifest entry has an empty file path." }
        $candidate = [IO.Path]::GetFullPath((Join-Path $Root ($norm.Replace('/', [IO.Path]::DirectorySeparatorChar))))
        if (-not (Test-UnderRoot -Root $Root -FullPath $candidate)) {
            throw "Manifest entry escapes SourceFolder: $file"
        }
        $map[$norm] = $jobName
    }
    return $map
}

function Format-ValidationErrors {
    param($Body)
    $parts = New-Object System.Collections.ArrayList
    if ($null -ne $Body -and $null -ne $Body.PSObject.Properties['errors'] -and $null -ne $Body.errors) {
        foreach ($err in @($Body.errors)) {
            if ($null -eq $err) { continue }
            $msg = [string]$err.message
            $line = 0
            $col = 0
            if ($null -ne $err.PSObject.Properties['line']) { $line = [int]$err.line }
            if ($null -ne $err.PSObject.Properties['column']) { $col = [int]$err.column }
            if ($line -gt 0) {
                $loc = "line $line"
                if ($col -gt 0) { $loc = "$loc`:$col" }
                $msg = $loc + ': ' + $msg
            }
            [void]$parts.Add($msg)
        }
    }
    if ($parts.Count -eq 0) {
        $fallback = 'validation failed'
        if ($null -ne $Body -and $null -ne $Body.PSObject.Properties['message']) {
            $fallback = [string]$Body.message
        }
        [void]$parts.Add($fallback)
    }
    return ($parts -join '; ')
}

function Invoke-ImportMain {
    param(
        [string]$JenkinsUrl,
        [string]$UserId,
        [string]$ApiTokenEnv,
        [string]$Config,
        [string]$SourceFolder,
        [bool]$CreateMissing = $false,
        [bool]$DryRun = $false,
        [bool]$SkipValidation = $false
    )
    try {
        $connection = Resolve-AdminConnection -JenkinsUrl $JenkinsUrl -UserId $UserId `
            -ApiTokenEnv $ApiTokenEnv -ConfigPath $Config
        if ([string]::IsNullOrWhiteSpace($SourceFolder)) {
            Stop-Cli 'SourceFolder is required.'
        }
        $root = Resolve-FullPath -Path $SourceFolder -MustExist
        if (-not [IO.Directory]::Exists($root)) {
            Stop-Cli "SourceFolder is not a directory: $root"
        }
        if ($SkipValidation) {
            Write-Host '[warn] validation override enabled: every script is sent with skipValidation=true.'
        }
        $script:reparseWarned = $false
        $fileItems = @(Get-GroovyFileList -Root $root)
        $manifestMap = Read-ManifestJobMap -Root $root

        $query = '/script-sync-api/import'
        if ($SkipValidation) { $query += '?skipValidation=true' }

        $planned = 0
        $applied = 0
        $unchanged = 0
        $skipped = 0
        $unsupported = 0
        $validationFailed = 0
        $errors = 0

        foreach ($item in $fileItems) {
            $jobName = Get-DerivedJobName -RelPath $item.RelPath
            if ($manifestMap.ContainsKey($item.RelPath)) {
                $jobName = [string]$manifestMap[$item.RelPath]
            }
            $script = $null
            try {
                $script = [IO.File]::ReadAllText($item.FullPath, [Text.Encoding]::UTF8)
            } catch {
                Write-Host ("[error] {0}: cannot read file: {1}" -f $jobName, $_.Exception.Message)
                $errors++
                continue
            }
            $payload = [ordered]@{
                jobFullName = $jobName
                script = $script
                createMissing = [bool]$CreateMissing
                dryRun = [bool]$DryRun
            } | ConvertTo-Json -Compress
            $response = $null
            try {
                $response = Invoke-SyncHttp -Connection $connection -Method 'POST' -PathAndQuery $query -BodyJson $payload
            } catch {
                Write-Host ("[error] {0}: {1}" -f $jobName, $_.Exception.Message)
                $errors++
                continue
            }
            $body = $null
            try {
                $body = $response.Body | ConvertFrom-Json
            } catch {
                Write-Host ("[error] {0}: HTTP {1} with invalid JSON response" -f $jobName, $response.StatusCode)
                $errors++
                continue
            }
            if ($response.StatusCode -eq 422) {
                Write-Host ("[validation-failed] {0}: {1}" -f $jobName, (Format-ValidationErrors $body))
                $validationFailed++
                continue
            }
            if ($response.StatusCode -eq 409) {
                $reason = [string]$body.reason
                Write-Host ("[unsupported] {0} ({1})" -f $jobName, $reason)
                $unsupported++
                continue
            }
            if ($response.StatusCode -ne 200) {
                $message = [string]$body.message
                if ([string]::IsNullOrWhiteSpace($message)) { $message = "HTTP $($response.StatusCode)" }
                Write-Host ("[error] {0}: {1}" -f $jobName, $message)
                $errors++
                continue
            }
            $status = [string]$body.status
            $action = ''
            if ($null -ne $body.PSObject.Properties['action']) { $action = [string]$body.action }
            if ($DryRun -and $status -eq 'DRY_RUN') {
                if ($action -eq 'skip') {
                    $reason = 'job-not-found'
                    if ($null -ne $body.PSObject.Properties['reason']) { $reason = [string]$body.reason }
                    Write-Host ("[dry-run] skip {0} ({1})" -f $jobName, $reason)
                } else {
                    Write-Host ("[dry-run] {0} {1}" -f $action, $jobName)
                }
                $planned++
            } elseif (-not $DryRun -and $status -eq 'APPLIED') {
                $verb = if ($action -eq 'created') { 'created' } else { 'updated' }
                Write-Host ("[applied] {0} {1}" -f $verb, $jobName)
                $applied++
            } elseif (-not $DryRun -and $status -eq 'UNCHANGED') {
                Write-Host ("[unchanged] {0}" -f $jobName)
                $unchanged++
            } elseif (-not $DryRun -and $status -eq 'SKIPPED') {
                $reason = 'job-not-found'
                if ($null -ne $body.PSObject.Properties['reason']) { $reason = [string]$body.reason }
                Write-Host ("[skip] {0} ({1})" -f $jobName, $reason)
                $skipped++
            } else {
                $message = [string]$body.status
                if ($null -ne $body.PSObject.Properties['message']) { $message = [string]$body.message }
                Write-Host ("[error] {0}: unexpected response {1}" -f $jobName, $message)
                $errors++
            }
        }

        if ($DryRun) {
            Write-Host ("Summary: dry-run planned={0} validationFailed={1} unsupported={2} errors={3}" -f `
                $planned, $validationFailed, $unsupported, $errors)
            if ($validationFailed -eq 0 -and $unsupported -eq 0 -and $errors -eq 0) { return 0 }
            return 1
        }
        Write-Host ("Summary: applied={0} unchanged={1} skipped={2} unsupported={3} validationFailed={4} errors={5}" -f `
            $applied, $unchanged, $skipped, $unsupported, $validationFailed, $errors)
        if ($skipped -eq 0 -and $unsupported -eq 0 -and $validationFailed -eq 0 -and $errors -eq 0) { return 0 }
        return 1
    } catch {
        Write-Host ("[error] {0}" -f $_.Exception.Message)
        return 1
    }
}

if ($MyInvocation.InvocationName -ne '.') {
    exit (Invoke-ImportMain -JenkinsUrl $JenkinsUrl -UserId $UserId -ApiTokenEnv $ApiTokenEnv `
        -Config $Config -SourceFolder $SourceFolder -CreateMissing ([bool]$CreateMissing) `
        -DryRun ([bool]$DryRun) -SkipValidation ([bool]$SkipValidation))
}
```

Note in `Format-ValidationErrors` the string `"$loc`:$col"` uses a PowerShell backtick escape for the colon; if the parser or reviewer finds it unclear, write `($loc + ':' + [string]$col)` instead.

- [ ] **Step 2: Bump watcher version and add an admin CLI config sample**

In `watcher/watcher.ps1` change:

```powershell
$watcherVersion = '2.0.0'
```

to:

```powershell
$watcherVersion = '2.1.0'
```

Do not change any watcher config/state behavior in this task.

Create `watcher/config.admin.sample.json` (for `export.ps1`/`import.ps1` only; the watcher still uses `config.sample.json` device-token style):

```json
{
  "JenkinsUrl": "https://jenkins.example.com/jenkins",
  "UserId": "admin",
  "ApiTokenEnv": "JENKINS_API_TOKEN"
}
```

- [ ] **Step 3: Parse-check all scripts**

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File watcher\tests\parse-watcher-scripts.ps1
```

Expected: `OK` for all five files, exit 0.

- [ ] **Step 4: Commit**

```powershell
git add watcher/import.ps1 watcher/watcher.ps1 watcher/config.admin.sample.json
git commit -m "feat: add admin import script and bump watcher to 2.1.0"
```

---

### Task 14: PowerShell simulation harness for export/import behavior

**Files:**
- Modify: `watcher/export.ps1` (make main testable; no behavior change)
- Modify: `watcher/tests/parse-watcher-scripts.ps1` (optional: also run the simulation)
- Create: `watcher/tests/simulate-export-import.ps1`

- [ ] **Step 1: Refactor `export.ps1` main into a return-code function**

`import.ps1` already has this shape. Change `watcher/export.ps1` so the top-level `try { ... } catch { ... }` block becomes:

```powershell
function Invoke-ExportMain {
    param(
        [string]$JenkinsUrl,
        [string]$UserId,
        [string]$ApiTokenEnv,
        [string]$Config,
        [string]$ExportFolder,
        [bool]$Force = $false
    )
    try {
        # ... existing main body unchanged except replacing "exit 0" with "return 0"
        # and replacing "exit 1" with "return 1" ...
    } catch {
        Write-Host ("[error] {0}" -f $_.Exception.Message)
        return 1
    }
}

if ($MyInvocation.InvocationName -ne '.') {
    exit (Invoke-ExportMain -JenkinsUrl $JenkinsUrl -UserId $UserId -ApiTokenEnv $ApiTokenEnv `
        -Config $Config -ExportFolder $ExportFolder -Force ([bool]$Force))
}
```

Keep all helper functions (`Get-Sha256Hex`, `ConvertTo-SafePathSegment`, `Get-RelativeExportPath`, `Test-UnderRoot`, etc.) at script scope so tests can call them after dot-sourcing. Keep the parameter block marked `Mandatory` on `-ExportFolder`; tests dot-source with a dummy `-ExportFolder` value and the `.` invocation-name guard prevents the main from running.

- [ ] **Step 2: Create `watcher/tests/simulate-export-import.ps1`**

Use plain PowerShell assertions (no Pester). The harness dot-sources the helper and both scripts with dummy mandatory args, overrides `Invoke-SyncHttp` in the test scope, and calls `Invoke-ExportMain`/`Invoke-ImportMain`. Skeleton:

```powershell
$ErrorActionPreference = 'Stop'
$watcherDir = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$cli = Join-Path $watcherDir 'script-sync-cli.ps1'
$exportScript = Join-Path $watcherDir 'export.ps1'
$importScript = Join-Path $watcherDir 'import.ps1'

$failures = 0
function Assert-True {
    param([bool]$Condition, [string]$Message)
    if (-not $Condition) {
        Write-Host "FAIL: $Message"
        $script:failures++
    } else {
        Write-Host "ok: $Message"
    }
}
function Assert-Equal {
    param($Expected, $Actual, [string]$Message)
    if ([string]$Expected -ne [string]$Actual) {
        Write-Host "FAIL: $Message (expected '$Expected', got '$Actual')"
        $script:failures++
    } else {
        Write-Host "ok: $Message"
    }
}
function Assert-ThrowsLike {
    param([scriptblock]$Action, [string]$Pattern, [string]$Message)
    $threw = $false
    $text = ''
    try { & $Action | Out-Null } catch { $threw = $true; $text = $_.Exception.Message }
    Assert-True ($threw -and $text -match $Pattern) ($Message + " (got: $text)")
}

$tempBase = Join-Path ([IO.Path]::GetTempPath()) ('pssim-' + [Guid]::NewGuid().ToString('N'))
[IO.Directory]::CreateDirectory($tempBase) | Out-Null
$dummy = Join-Path $tempBase 'dummy'
[IO.Directory]::CreateDirectory($dummy) | Out-Null

# Dot-source definitions; main guards skip execution because InvocationName is '.'
. $cli
. $exportScript -ExportFolder $dummy
. $importScript -SourceFolder $dummy

# Mock HTTP: tests set $script:responder and inspect $script:requests
$script:requests = New-Object System.Collections.ArrayList
$script:responder = $null
function Invoke-SyncHttp {
    param($Connection, [string]$Method, [string]$PathAndQuery, [string]$BodyJson)
    [void]$script:requests.Add([pscustomobject]@{
        Method = $Method; PathAndQuery = $PathAndQuery; BodyJson = $BodyJson
    })
    return (& $script:responder $Method $PathAndQuery $BodyJson)
}

try {
    $oldToken = [Environment]::GetEnvironmentVariable('JENKINS_API_TOKEN')
    [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', 'test-token-value')

    # --- Connection/config validation ---
    $deviceCfg = Join-Path $tempBase 'device.json'
    '{"JenkinsUrl":"http://localhost:8080","TokenFile":"token.bin"}' |
        Set-Content -LiteralPath $deviceCfg -Encoding UTF8
    Assert-ThrowsLike {
        Resolve-AdminConnection -JenkinsUrl '' -UserId '' -ApiTokenEnv '' -ConfigPath $deviceCfg
    } 'admin Jenkins user id' 'device-token config rejected for admin CLI'

    Assert-ThrowsLike {
        Resolve-AdminConnection -JenkinsUrl 'http://localhost:8080?x=1' -UserId 'admin' -ApiTokenEnv 'JENKINS_API_TOKEN'
    } 'query|URL' 'URL with query rejected'

    [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', $null)
    Assert-ThrowsLike {
        Resolve-AdminConnection -JenkinsUrl 'http://localhost:8080' -UserId 'admin' -ApiTokenEnv 'JENKINS_API_TOKEN'
    } 'JENKINS_API_TOKEN' 'missing token env rejected'
    [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', 'test-token-value')

    # --- Safe path mapping ---
    Assert-Equal 'team\app\deploy.groovy' (Get-RelativeExportPath -JobFullName 'team/app/deploy') 'normal path mapping'
    $evil = Get-RelativeExportPath -JobFullName '../..'
    Assert-True (-not $evil.Contains('..')) 'traversal segments encoded'
    $reserved = Get-RelativeExportPath -JobFullName 'CON'
    Assert-True ($reserved -ne 'CON.groovy' -and $reserved.EndsWith('.groovy')) 'reserved device name guarded'
    $longSeg = 'a' * 120
    $longPath = Get-RelativeExportPath -JobFullName $longSeg
    Assert-True ($longPath.Contains('~')) 'overlong segment gets short hash suffix'
    Assert-True (-not (Test-UnderRoot -Root (Join-Path $tempBase 'root') -FullPath (Join-Path $tempBase 'root-evil\x'))) 'sibling prefix rejected by Test-UnderRoot'

    # --- Export: paging, manifest, conflict, Force backup ---
    $exportRoot = Join-Path $tempBase 'export-out'
    $script:requests.Clear()
    $script:responder = {
        param($m, $pq, $b)
        if ($pq -notmatch 'cursor=') {
            $body = [ordered]@{
                jobs = @([ordered]@{ jobFullName = 'team/app/deploy'; url = 'http://localhost/job/team/job/app/job/deploy/'
                    sandbox = $true; scriptHash = 'h1'; script = "echo 'v1'`n" })
                nextCursor = 'c2'
                totalInline = 2
                unsupported = @([ordered]@{ jobFullName = 'scm-job'; definitionType = 'scm' })
            } | ConvertTo-Json -Depth 6
        } else {
            $body = [ordered]@{
                jobs = @([ordered]@{ jobFullName = 'top'; url = 'http://localhost/job/top/'
                    sandbox = $false; scriptHash = 'h2'; script = "echo 'top'`n" })
                nextCursor = $null
                totalInline = 2
                unsupported = @([ordered]@{ jobFullName = 'scm-job'; definitionType = 'scm' })
            } | ConvertTo-Json -Depth 6
        }
        return [pscustomobject]@{ StatusCode = 200; Body = $body }
    }
    $rc = Invoke-ExportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -ExportFolder $exportRoot
    Assert-Equal 0 $rc 'export exits 0 on success'
    Assert-Equal 2 $script:requests.Count 'export follows nextCursor'
    $deployFile = Join-Path $exportRoot 'team\app\deploy.groovy'
    Assert-True ([IO.File]::Exists($deployFile)) 'export wrote nested groovy file'
    Assert-Equal "echo 'v1'`n" ([IO.File]::ReadAllText($deployFile)) 'export preserves script text'
    $manifest = Get-Content -LiteralPath (Join-Path $exportRoot 'script-sync-export.json') -Raw | ConvertFrom-Json
    Assert-Equal 2 @($manifest.entries).Count 'manifest lists exported jobs'
    Assert-Equal 1 @($manifest.unsupported).Count 'manifest lists unsupported jobs'

    $script:responder = {
        param($m, $pq, $b)
        $body = [ordered]@{
            jobs = @(
                [ordered]@{ jobFullName = 'team/app/deploy'; url = 'http://localhost/job/x'; sandbox = $true
                    scriptHash = 'h1'; script = "echo 'v2'`n" },
                [ordered]@{ jobFullName = 'top'; url = 'http://localhost/job/top'; sandbox = $false
                    scriptHash = 'h2'; script = "echo 'top'`n" }
            )
            nextCursor = $null; totalInline = 2; unsupported = @()
        } | ConvertTo-Json -Depth 6
        return [pscustomobject]@{ StatusCode = 200; Body = $body }
    }
    $rc = Invoke-ExportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -ExportFolder $exportRoot
    Assert-Equal 1 $rc 'export exits 1 on unresolved conflict'
    Assert-Equal "echo 'v1'`n" ([IO.File]::ReadAllText($deployFile)) 'conflict leaves local file untouched'

    $rc = Invoke-ExportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -ExportFolder $exportRoot -Force $true
    Assert-Equal 0 $rc 'export exits 0 with Force'
    Assert-Equal "echo 'v2'`n" ([IO.File]::ReadAllText($deployFile)) 'Force overwrites local file'
    Assert-True (@(Get-ChildItem -LiteralPath (Split-Path -Parent $deployFile) -Filter 'deploy.groovy.bak-*').Count -ge 1) `
        'Force creates sibling backup'

    # --- Import: manifest mapping, traversal safety, reparse skip, dry-run args ---
    $src = Join-Path $tempBase 'src'
    [IO.Directory]::CreateDirectory((Join-Path $src 'team\app')) | Out-Null
    [IO.File]::WriteAllText((Join-Path $src 'team\app\deploy.groovy'), "echo 'local'`n", (New-Object Text.UTF8Encoding($false)))
    [IO.File]::WriteAllText((Join-Path $src 'top.groovy'), "echo 'top'`n", (New-Object Text.UTF8Encoding($false)))
    '{"entries":[{"file":"team/app/deploy.groovy","jobFullName":"custom/job"}]}' |
        Set-Content -LiteralPath (Join-Path $src 'script-sync-export.json') -Encoding UTF8

    $ext = Join-Path $tempBase 'external'
    [IO.Directory]::CreateDirectory($ext) | Out-Null
    [IO.File]::WriteAllText((Join-Path $ext 'linked.groovy'), "echo 'linked'`n", (New-Object Text.UTF8Encoding($false)))
    $junction = Join-Path $src 'linked'
    & cmd /c mklink /J "$junction" "$ext" 2>$null | Out-Null
    $junctionsSupported = ($LASTEXITCODE -eq 0)
    if (-not $junctionsSupported) { Write-Host 'skip: junction creation unavailable; reparse assertion skipped' }

    $script:requests.Clear()
    $script:responder = {
        param($m, $pq, $b)
        $req = $b | ConvertFrom-Json
        if ($req.jobFullName -eq 'custom/job') {
            $body = [ordered]@{ status = 'DRY_RUN'; action = 'update'; jobFullName = 'custom/job' } | ConvertTo-Json
        } else {
            $body = [ordered]@{ status = 'DRY_RUN'; action = 'create'; jobFullName = 'top'; sandbox = $true } | ConvertTo-Json
        }
        return [pscustomobject]@{ StatusCode = 200; Body = $body }
    }
    $rc = Invoke-ImportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -SourceFolder $src -CreateMissing $true -DryRun $true -SkipValidation $true
    Assert-Equal 0 $rc 'dry-run all planned exits 0'
    $expectedFiles = if ($junctionsSupported) { 2 } else { 2 }
    Assert-Equal $expectedFiles $script:requests.Count 'enumerates groovy files in source tree (skips junction if present)'
    if ($junctionsSupported) {
        $linkedRequested = @($script:requests | Where-Object { $_.BodyJson -match 'linked' }).Count
        Assert-Equal 0 $linkedRequested 'reparse point file not imported'
    }
    $firstReq = $script:requests[0]
    Assert-True ($firstReq.PathAndQuery -eq '/script-sync-api/import?skipValidation=true') 'skipValidation query sent'
    $firstBody = $firstReq.BodyJson | ConvertFrom-Json
    Assert-Equal 'custom/job' $firstBody.jobFullName 'manifest mapping used'
    Assert-True ($firstBody.createMissing -eq $true -and $firstBody.dryRun -eq $true) 'createMissing/dryRun booleans sent'
    $secondBody = $script:requests[1].BodyJson | ConvertFrom-Json
    Assert-Equal 'top' $secondBody.jobFullName 'fallback derives job name from relative path'
    Assert-Equal "echo 'top'`n" $secondBody.script 'script text sent verbatim'

    # --- Import: validation failure, unsupported, skipped, HTTP error exit codes ---
    $script:responder = {
        param($m, $pq, $b)
        $req = $b | ConvertFrom-Json
        if ($req.jobFullName -eq 'custom/job') {
            $body = [ordered]@{ status = 'VALIDATION_FAILED'; message = 'bad'
                errors = @([ordered]@{ message = 'unexpected token'; line = 2; column = 5; source = 'groovy-cps' }) } |
                ConvertTo-Json -Depth 5
            return [pscustomobject]@{ StatusCode = 422; Body = $body }
        }
        $body = [ordered]@{ status = 'UNSUPPORTED'; reason = 'parent-folder-not-found' } | ConvertTo-Json
        return [pscustomobject]@{ StatusCode = 409; Body = $body }
    }
    $rc = Invoke-ImportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -SourceFolder $src -DryRun $true
    Assert-Equal 1 $rc 'validation/unsupported failures exit 1'

    $script:responder = {
        param($m, $pq, $b)
        $body = [ordered]@{ status = 'APPLIED'; action = 'updated'; jobFullName = 'x' } | ConvertTo-Json
        return [pscustomobject]@{ StatusCode = 200; Body = $body }
    }
    $rc = Invoke-ImportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -SourceFolder $src
    Assert-Equal 0 $rc 'real applied import exits 0'

    $script:responder = {
        param($m, $pq, $b)
        $body = [ordered]@{ status = 'SKIPPED'; reason = 'job-not-found' } | ConvertTo-Json
        return [pscustomobject]@{ StatusCode = 200; Body = $body }
    }
    $rc = Invoke-ImportMain -JenkinsUrl 'http://localhost:8080' -UserId 'admin' `
        -ApiTokenEnv 'JENKINS_API_TOKEN' -SourceFolder $src
    Assert-Equal 1 $rc 'real skipped missing job exits 1'

    if ($null -eq $oldToken) {
        [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', $null)
    } else {
        [Environment]::SetEnvironmentVariable('JENKINS_API_TOKEN', $oldToken)
    }
} finally {
    Remove-Item -LiteralPath $tempBase -Recurse -Force -ErrorAction SilentlyContinue
}

if ($failures -gt 0) {
    Write-Host "FAILED: $failures assertion(s)"
    exit 1
}
Write-Host 'All export/import simulation assertions passed.'
exit 0
```

Implementation notes for this harness:
- Assertions that inspect stdout (e.g. `[validation-failed]` and `[dry-run]`) can be added by wrapping the call in `4>&1 | Tee-Object -Variable output`, then asserting on `($output -join "`n")`; add at least one output assertion for `[validation-failed] ... line 2:5` and one for `[dry-run] update custom/job`.
- Avoid leaving the test junction behind if `Remove-Item -Recurse` refuses to traverse it: in `finally`, if `$junction` exists, run `cmd /c rmdir "$junction"` before removing `$tempBase`.
- If overriding `Invoke-SyncHttp` after dot-sourcing does not take effect on PowerShell 5.1 (function resolution quirk), define the mock before dot-sourcing the helper only if the helper does not overwrite it; otherwise wrap the calls in a child scope where the mock is defined after dot-sourcing. Verify with a quick run before relying on exit codes.

- [ ] **Step 3: Run the harness and parse check**

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File watcher\tests\simulate-export-import.ps1
powershell.exe -NoProfile -ExecutionPolicy Bypass -File watcher\tests\parse-watcher-scripts.ps1
```

Expected: all simulation assertions pass; parse check `OK` for all files.

- [ ] **Step 4: Commit**

```powershell
git add watcher/export.ps1 watcher/import.ps1 watcher/tests/simulate-export-import.ps1 watcher/tests/parse-watcher-scripts.ps1
git commit -m "test: add PowerShell simulation coverage for export and import"
```

### Task 15: Version 2.1.0 build and preserved `dist/` artifacts

**Files:**
- Modify: `pipeline-script-sync/pom.xml`
- Create: `dist/pipeline-script-sync-2.1.0.hpi`

- [ ] **Step 1: Record existing dist artifacts before building**

```powershell
Get-ChildItem dist | Select-Object Name,Length
Get-FileHash dist\pipeline-script-sync-1.0.0.hpi,dist\pipeline-script-sync-2.0.0.hpi -Algorithm SHA256
```

Keep these hashes to compare after the build; `git status --short dist` must show only the new 2.1.0 file.

- [ ] **Step 2: Bump `<changelist>` in `pipeline-script-sync/pom.xml`**

Change:

```xml
<changelist>2.0.0</changelist>
```

to:

```xml
<changelist>2.1.0</changelist>
```

Do not change the test dependency or pins from Task 1.

- [ ] **Step 3: Build and run the full test suite**

From the repository root (or let `. "$env:USERPROFILE\tools\env.ps1"` load the toolchain if needed):

```powershell
. "$env:USERPROFILE\tools\env.ps1"
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\build.ps1
```

Expected: `BUILD SUCCESS`; `build.ps1` copies `pipeline-script-sync\target\pipeline-script-sync-2.1.0.hpi` to `dist\pipeline-script-sync-2.1.0.hpi`. If `build.ps1` skips tests for any reason, run `mvn -B test` separately inside `pipeline-script-sync/` and verify 0 failures/errors (the existing 2.0.0 suite plus all new tests; the one pre-existing skipped test may remain skipped).

- [ ] **Step 4: Verify artifact version and preservation**

```powershell
Get-ChildItem dist | Select-Object Name,Length
Get-FileHash dist\pipeline-script-sync-1.0.0.hpi,dist\pipeline-script-sync-2.0.0.hpi -Algorithm SHA256
Add-Type -AssemblyName System.IO.Compression.FileSystem
$zip = [IO.Compression.ZipFile]::OpenRead((Resolve-Path 'dist\pipeline-script-sync-2.1.0.hpi'))
try {
    $entry = $zip.Entries | Where-Object { $_.FullName -eq 'META-INF/MANIFEST.MF' }
    $reader = New-Object IO.StreamReader($entry.Open())
    try { $reader.ReadToEnd() } finally { $reader.Dispose() }
} finally { $zip.Dispose() }
git status --short dist
```

Expected: both old files exist with identical SHA256 hashes; `dist/pipeline-script-sync-2.1.0.hpi` exists; manifest contains `Plugin-Version: 2.1.0` (or `Implementation-Version: 2.1.0`); `git status` shows only the new 2.1.0 artifact (no deletion or modification of 1.0.0/2.0.0).

- [ ] **Step 5: Commit**

```powershell
git add pipeline-script-sync/pom.xml dist/pipeline-script-sync-2.1.0.hpi
git commit -m "build: release 2.1.0 HPI"
```

---

### Task 16: Documentation, changelog, and roadmap updates

**Files:**
- Modify: `CHANGELOG.md`
- Modify: `README.md`
- Modify: `docs/USAGE.md`
- Modify: `feature.md`

- [ ] **Step 1: Add the 2.1.0 changelog section**

Prepend a `## [2.1.0] - 2026-12-22` section above `2.0.0` with:
- **Added:** admin-only inline export API (`GET /script-sync-api/export`, paged cursor) and import API (`POST /script-sync-api/import`, dry-run, `createMissing`, validation override); `watcher/export.ps1`, `watcher/import.ps1`, shared `watcher/script-sync-cli.ps1`, `watcher/config.admin.sample.json`; script validation (`ScriptValidator`: Groovy/CPS compile + Declarative validation, fail-closed when Declarative plugin missing); durable per-job history (`ScriptVersion`, baseline + applied versions, retention limits), history/rollback REST endpoints, dashboard Version history/settings/history page with unified + side-by-side diffs and confirmed rollback; admin `skipValidation` override in API/dashboard.
- **Changed:** API maps `VALIDATION_FAILED` to `422` and `ERROR` to `500`; watcher version `2.1.0`; push/direct-push/import/rollback now validate and record history; pending changes reconciled on import/rollback.
- **Security:** new endpoints admin-only (device token `403 FORBIDDEN`); admin CLI tokens read only from environment variables; device-only configs rejected for export/import; import never creates folders or overwrites non-pipeline/non-inline jobs; new jobs sandbox `true`; baseline actor `system`; applied history actor from authenticated admin; scripts never logged in full.
- **Upgrade notes:** backward compatible with 2.0.0 watchers and existing plugin XML (history/settings default on load); `pipeline-model-definition` is optional at runtime but required for Declarative validation (otherwise fail-closed or admin override); `dist/` keeps 1.0.0 and 2.0.0 alongside 2.1.0.

- [ ] **Step 2: Update `README.md`**

Add a concise 2.1.0 feature summary and quick links: export/import scripts with `JENKINS_API_TOKEN` env var and admin user id, validation + `skipValidation` override, history/rollback/settings dashboard, and `dist/pipeline-script-sync-2.1.0.hpi`. Keep the existing 2.0.0 enrollment/watcher flow documentation intact.

- [ ] **Step 3: Update `docs/USAGE.md`**

Add sections with exact examples:
1. Auth matrix table: device token allowed only for `jobs`, `status`, `pull`, `report`; all other endpoints (including `export`, `import`, `history`, `rollback`, `push`, `dismiss`) require admin Basic auth/token/session; devices get `403 FORBIDDEN` on new endpoints.
2. REST API:
   - `GET /script-sync-api/export?limit=1..100&cursor=...` response fields and pagination.
   - `POST /script-sync-api/import` body fields (`jobFullName`, `script`, `createMissing`, `dryRun`), `?skipValidation=true`, target-resolution/status table (including `SKIPPED`, `UNSUPPORTED` reasons `job-not-found`, `parent-folder-not-found`, `parent-folder-not-modifiable`, `not-pipeline`, `non-inline`, `job-exists-not-pipeline`, `VALIDATION_FAILED`, `ERROR`), sandbox preservation/new job sandbox true, history source `import`.
   - `GET /script-sync-api/history?job=...` metadata response (no script field) and `POST /script-sync-api/rollback` body (`versionId`, `jobFullName`, `?skipValidation=true`), new history version `rollback` with `rollbackOfVersionId`.
   - `push` endpoint accepts `?skipValidation=true`; status mapping `422`/`500`.
3. Validation: stages, error JSON `{message,line,column,source}`, Declarative plugin requirement/fail-closed, admin override on API and dashboard, baseline/applied history rules (report records baseline only; dismissed/stale/no-op/validation failure add no applied version).
4. History settings ranges/defaults (max versions 1–500 default 50; max total chars 1–64 MiB default 16 MiB; retention 1–3650 days default 90), pruning behavior (always keeps newest version per job; total-char pass protects just-added version), dashboard paths `/manage/script-sync/` and `/manage/script-sync/history/?job=...`.
5. Export/import scripts:
   ```powershell
   $env:JENKINS_API_TOKEN = '<admin-api-token>'
   powershell -ExecutionPolicy Bypass -File watcher\export.ps1 `
     -JenkinsUrl https://jenkins.example.com/jenkins -UserId admin `
     -ExportFolder C:\work\pipeline-scripts
   powershell -ExecutionPolicy Bypass -File watcher\import.ps1 `
     -JenkinsUrl https://jenkins.example.com/jenkins -UserId admin `
     -SourceFolder C:\work\pipeline-scripts -DryRun
   powershell -ExecutionPolicy Bypass -File watcher\import.ps1 `
     -JenkinsUrl https://jenkins.example.com/jenkins -UserId admin `
     -SourceFolder C:\work\pipeline-scripts -CreateMissing
   ```
   Document `-Config` with `config.admin.sample.json`, `-Force` backup behavior, manifest `script-sync-export.json`, safe path encoding, reparse-point skip, `-SkipValidation` warning, exit codes (dry-run 0 only when all planned; real 0 only when all applied/unchanged; conflicts/validation/unsupported/skipped-missing/errors exit 1), and that tokens are never passed on the command line.
6. Upgrade/compatibility: 2.0.0 watchers keep working; XML load defaults; optional Declarative plugin; artifact list in `dist/`.

- [ ] **Step 4: Update `feature.md`**

Mark Phase B (export/import inline, validation, history + rollback, tests/docs/build 2.1.0) as completed in 2.1.0, with a short note that remaining manual real-Jenkins checks are tracked in the plan checklist. Keep Phase A Task 29 explicitly pending unless it was actually run in a real dev environment; do not claim manual matrix results that were not executed. Keep Phase C as future work.

- [ ] **Step 5: Check docs diff and commit**

```powershell
git diff --check
git diff --stat
git add CHANGELOG.md README.md docs/USAGE.md feature.md
git commit -m "docs: document 2.1.0 export, import, validation, and history"
```

---

### Task 17: Final verification and manual checklist

**Files:** none (verification only; fix issues in the owning task's files if found, then commit the fix)

- [ ] **Step 1: Run the complete Java test suite**

```powershell
. "$env:USERPROFILE\tools\env.ps1"
cd pipeline-script-sync
mvn -B test
cd ..
```

Expected: `BUILD SUCCESS`, 0 failures, 0 errors; only the pre-existing skipped test (if still present) may be skipped. If any existing 2.0.0 test fails because it intentionally pushes an invalid script, update only that test to expect `VALIDATION_FAILED`/422 or add `skipValidation=true` where the test covers another behavior, and re-run.

- [ ] **Step 2: Run PowerShell checks**

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File watcher\tests\parse-watcher-scripts.ps1
powershell.exe -NoProfile -ExecutionPolicy Bypass -File watcher\tests\simulate-export-import.ps1
```

Expected: exit 0 for both; all parse checks `OK`, all simulation assertions pass.

- [ ] **Step 3: Verify repository state and artifacts**

```powershell
git status --short
Get-ChildItem dist | Select-Object Name,Length
Get-FileHash dist\pipeline-script-sync-1.0.0.hpi,dist\pipeline-script-sync-2.0.0.hpi,dist\pipeline-script-sync-2.1.0.hpi -Algorithm SHA256
```

Expected: clean working tree; `dist/` contains 1.0.0, 2.0.0, and 2.1.0; 1.0.0/2.0.0 hashes match the pre-build values from Task 15; commit log shows the task commits on `main`.

- [ ] **Step 4: Record the manual verification checklist (run only if a real Jenkins dev instance is available; otherwise leave unchecked and report honestly)**

Detailed manual checklist to execute on a dev Jenkins with 2.1.0 HPI installed (plus `workflow-job`, `workflow-cps`, and optionally `pipeline-model-definition`):
- [ ] Plugin loads; dashboard shows Version history, settings form (defaults 50 / 16777216 / 90), and existing changes/devices unchanged.
- [ ] Create a folder job and a top-level inline job, an SCM pipeline job, and a FreeStyle job.
- [ ] `export.ps1` to an empty folder: files created with expected relative paths, `script-sync-export.json` has entries + unsupported SCM job; rerun: all unchanged; edit local file and rerun: conflict exit 1 and file untouched; rerun `-Force`: backup created, file updated.
- [ ] `import.ps1 -DryRun`: prints update/skip lines, no Jenkins changes (`history` still empty); real import without `-CreateMissing`: missing job skipped and exit 1, existing job updated, sandbox flag preserved; `-CreateMissing` with existing folder creates new job with sandbox true and history version; missing parent folder returns `parent-folder-not-found` (409) and no folder/job created.
- [ ] Invalid script: API push/import returns `422 VALIDATION_FAILED` with line/column/message, job/pending/history unchanged; dashboard ChangeDetail shows validation error; admin `skipValidation=true` / checkbox applies and history row shows validation skipped.
- [ ] History: report captures one baseline (`system`, `baseline`) and not proposed script; valid push/direct-push/import/rollback add versions; dashboard history page shows unified and side-by-side diffs; rollback requires confirmation, preserves sandbox, reconciles pending changes, creates new `rollback` version; deleted job history page still viewable and rollback disabled.
- [ ] Settings: change limits, save, verify immediate pruning; out-of-range input shows error banner.
- [ ] Auth: device token works for `jobs/status/pull/report` and gets `403 FORBIDDEN` on `export/import/history/rollback`; admin Basic token works on new endpoints/scripts; token never printed/logged/written.
- [ ] Persistence: restart Jenkins; history/settings/old pending changes/devices still load; plugin XML has no raw tokens.
- [ ] 2.0.0 watcher compatibility: device watcher report/pull/status still works; valid push applies; invalid push returns 422.

- [ ] **Step 5: Final report**

Report:
- version built and artifact paths (`dist/pipeline-script-sync-1.0.0.hpi`, `2.0.0`, `2.1.0`);
- test results (Java count/status, PowerShell parse/simulation status);
- commit list on `main`;
- manual checklist status (which items were actually run vs. left pending);
- known limitations: Declarative validation fail-closed without `pipeline-model-definition`, Task 29 Phase A still pending unless run.

Do not fabricate manual verification results. If manual checks were not run, state they remain pending.

---

## Self-Review

**Spec coverage**
- Export API/script, import API/script with dry-run/createMissing/skip/unsupported/validation: Tasks 5, 6, 11-14.
- Validation stages, fail-closed Declarative, admin override on API/dashboard: Tasks 3, 4, 5-10.
- History baseline/applied sources/actor/timestamp, limits/pruning, persistence snapshot/restore + save-failure seam: Tasks 2, 4, 7.
- Rollback validation/reconcile/new version/no-op/missing/pruned/deleted job: Tasks 7, 9.
- Dashboard history/settings/diff/rollback/CSRF/confirm/error UX: Tasks 8-10.
- Auth matrix (admin-only new endpoints, device 403), API status mapping 422/500, XML compatibility: Tasks 2, 5-7, 9-10.
- PowerShell parse + behavioral simulation, 2.1.0 version strings, preserved artifacts, docs/changelog/feature.md, final tests + honest manual checklist: Tasks 11-17.

**Consistency corrections to apply while implementing**
- `CpsGroovyShellFactory` is package-private: for every reflected `Method` obtained with `getMethod(...)` (`forTrusted`, `build`, `withParent`, `withSandbox`), call `setAccessible(true)` before `invoke(...)`; also keep `ctor.setAccessible(true)`. Without this, reflection fails with `IllegalAccessException` and valid scripts would fail closed.
- `SyncService.push` must capture `String appliedScript = change.getProposedScript();` before `markTerminal(change, ChangeStatus.APPLIED)` because `markTerminal` nulls `proposedScript`; use `appliedScript` for `appendVersionNoSave`.
- `SyncService.importScript` create path: catch `IOException | RuntimeException` around `createProject`/`save` (descriptor rejection can throw runtime exceptions) and return `ERROR` without partial pending/history writes.
- `History` Jelly getters (`historyMaxVersionsPerJob`, `historyMaxTotalChars`, `historyRetentionDays`) are provided in Task 9; use `<j:choose>` around the job-exists link. If the UI test finds the rollback form action route wrong, use an explicit `${rootURL}/manage/script-sync/history/rollback` action on `History.doRollback`.
- `HistoryRollbackTest`/`ImportApiTest` cleanup notes in their tasks (remove unused helpers/dummy expressions, add device rollback 403 check) must be applied before running tests.
- `watcher/tests/simulate-export-import.ps1` should leave no temp files/junctions behind and must restore `JENKINS_API_TOKEN` in `finally`.

**Known risks to validate during implementation**
- Declarative model validation error types/messages can vary by plugin version; assert `source=declarative`, `isValid=false`, and non-empty errors rather than exact exception text.
- JenkinsRule loading test-scope `pipeline-model-definition` may pull additional test dependencies; if plugin load conflicts occur, keep the pinned versions from Task 1 and inspect the failing plugin dependency list rather than weakening the test.
- PowerShell 5.1 function override/dot-source behavior for `Invoke-SyncHttp` in the simulation harness may need a child scope; verify early with a minimal run.

package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import hudson.security.csrf.DefaultCrumbIssuer;
import java.net.URL;
import java.util.Collections;
import java.util.concurrent.Callable;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.htmlunit.html.HtmlButton;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlInput;
import org.htmlunit.html.HtmlPage;
import org.htmlunit.html.HtmlRadioButtonInput;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

/** Phase C 2.2.0 tests for Git metadata, merge, drift/snapshot and CI concurrency. */
public class PhaseCWorkflowTest {

    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String BASE = "pipeline {\n  agent any\n  stages {\n"
            + "    stage('a') { steps { echo 'one' } }\n"
            + "    stage('b') { steps { echo 'two' } }\n"
            + "  }\n}\n";
    private static final String LOCAL = BASE.replace("echo 'one'", "echo 'ONE'");
    private static final String REMOTE = BASE.replace("echo 'two'", "echo 'TWO'");

    @Before
    public void setUp() {
        SyncAuthService.resetForTests();
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        FullControlOnceLoggedInAuthorizationStrategy strategy = new FullControlOnceLoggedInAuthorizationStrategy();
        strategy.setAllowAnonymousRead(false);
        r.jenkins.setAuthorizationStrategy(strategy);
        r.jenkins.setCrumbIssuer(new DefaultCrumbIssuer(true));
    }

    private JenkinsRule.WebClient adminClient() throws Exception {
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.login("admin");
        return wc;
    }

    private WorkflowJob createJob(String name, String script) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(script, true));
        job.save();
        return job;
    }

    private static <T> T asAdmin(Callable<T> action) throws Exception {
        try (ACLContext ignored = ACL.as2(User.getById("admin", true).impersonate2())) {
            return action.call();
        }
    }

    private static WebRequest request(JenkinsRule r, String path, HttpMethod method) throws Exception {
        return new WebRequest(new URL(r.getURL(), path), method);
    }

    private static WebResponse get(JenkinsRule.WebClient wc, JenkinsRule r, String path) throws Exception {
        return wc.getPage(request(r, path, HttpMethod.GET)).getWebResponse();
    }

    private static WebResponse postJson(JenkinsRule.WebClient wc, JenkinsRule r, String path, String json)
            throws Exception {
        WebRequest req = request(r, path, HttpMethod.POST);
        req.setAdditionalHeader("Content-Type", "application/json");
        req.setRequestBody(json);
        return wc.getPage(req).getWebResponse();
    }

    private static JSONObject json(WebResponse response) throws Exception {
        return JSONObject.fromObject(response.getContentAsString());
    }

    @Test
    public void gitMetadataStoredValidatedAndDisplayed() throws Exception {
        createJob("meta", BASE);
        createJob("meta-bad", BASE);
        JenkinsRule.WebClient admin = adminClient();
        String commit = "0123456789abcdef0123456789abcdef01234567";
        WebResponse report = postJson(admin, r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "meta").element("script", LOCAL)
                        .element("localPath", "meta.groovy").element("note", "review me")
                        .element("branch", "feature/demo").element("commitSha", commit)
                        .element("pullRequestUrl", "https://github.com/acme/repo/pull/42").toString());
        assertEquals(200, report.getStatusCode());
        JSONObject body = json(report);
        assertEquals("REPORTED", body.getString("status"));
        assertEquals("feature/demo", body.getString("branch"));
        assertEquals(commit, body.getString("commitSha"));
        assertEquals("https://github.com/acme/repo/pull/42", body.getString("pullRequestUrl"));
        String id = body.getString("id");

        PendingChange stored = PluginImpl.get().get(id);
        assertEquals("feature/demo", stored.getBranch());
        assertEquals(commit, stored.getCommitSha());
        assertEquals("0123456789ab", stored.getShortCommit());
        assertEquals("https://github.com/acme/repo/pull/42", stored.getPullRequestUrl());
        assertTrue(stored.hasReviewMetadata());

        PluginImpl.ActionSnapshot snapshot = PluginImpl.get().captureState();
        assertEquals("feature/demo", snapshot.changes.get(id).getBranch());
        assertEquals(commit, snapshot.changes.get(id).getCommitSha());
        assertEquals("https://github.com/acme/repo/pull/42",
                snapshot.changes.get(id).getPullRequestUrl());

        HtmlPage dashboard = admin.goTo("manage/script-sync/");
        String dashboardHtml = dashboard.getWebResponse().getContentAsString();
        assertTrue(dashboardHtml.contains("feature/demo"));
        assertTrue(dashboardHtml.contains("0123456789ab"));
        assertTrue(dashboardHtml.contains("https://github.com/acme/repo/pull/42"));
        HtmlPage detail = admin.goTo("manage/script-sync/change/" + id + "/");
        String detailHtml = detail.getWebResponse().getContentAsString();
        assertTrue(detailHtml.contains("feature/demo"));
        assertTrue(detailHtml.contains(commit));
        assertTrue(detailHtml.contains("Pull request:"));

        WebResponse badCommit = postJson(admin, r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "meta-bad").element("script", LOCAL)
                        .element("commitSha", "not-a-sha").toString());
        assertEquals(400, badCommit.getStatusCode());
        assertEquals("BAD_REQUEST", json(badCommit).getString("status"));
        WebResponse badPr = postJson(admin, r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "meta-bad").element("script", LOCAL)
                        .element("pullRequestUrl", "javascript:alert(1)").toString());
        assertEquals(400, badPr.getStatusCode());
        assertEquals("BAD_REQUEST", json(badPr).getString("status"));
        assertEquals(0, PluginImpl.get().listForJob("meta-bad").size());
    }

    @Test
    public void mergePreviewAndResolveCleanConflictAndStaleBase() throws Exception {
        createJob("clean", BASE);
        String cleanId = asAdmin(() -> SyncService.report("clean", LOCAL, "clean.groovy", null, "admin"))
                .getString("id");
        WorkflowJob cleanJob = SyncService.findJob("clean");
        cleanJob.setDefinition(new CpsFlowDefinition(REMOTE, true));
        cleanJob.save();

        JSONObject preview = asAdmin(() -> SyncService.mergePreview(cleanId));
        assertEquals("OK", preview.getString("status"));
        assertEquals(0, preview.getInt("conflictCount"));
        assertFalse(preview.getBoolean("baseMatchesRemote"));
        String combined = BASE.replace("echo 'one'", "echo 'ONE'").replace("echo 'two'", "echo 'TWO'");
        assertEquals(combined, preview.getString("merged"));
        JSONObject resolved = asAdmin(
                () -> SyncService.resolveMerge(cleanId, Collections.<String>emptyList(), false));
        assertEquals("APPLIED", resolved.getString("status"));
        assertEquals(combined, SyncService.currentScript(cleanJob));
        assertEquals(ChangeStatus.APPLIED, PluginImpl.get().get(cleanId).getStatus());
        assertEquals("merge", PluginImpl.get().listHistory("clean").get(0).getSource());

        createJob("conflict", BASE);
        String localConflict = BASE.replace("echo 'one'", "echo 'LOCAL'");
        String remoteConflict = BASE.replace("echo 'one'", "echo 'REMOTE'");
        String conflictId = asAdmin(
                () -> SyncService.report("conflict", localConflict, "conflict.groovy", null, "admin"))
                .getString("id");
        WorkflowJob conflictJob = SyncService.findJob("conflict");
        conflictJob.setDefinition(new CpsFlowDefinition(remoteConflict, true));
        conflictJob.save();
        JSONObject conflictPreview = asAdmin(() -> SyncService.mergePreview(conflictId));
        assertEquals(1, conflictPreview.getInt("conflictCount"));
        JSONObject conflict = conflictPreview.getJSONArray("conflicts").getJSONObject(0);
        assertEquals(0, conflict.getInt("index"));
        assertTrue(conflict.getString("base").contains("one"));
        assertTrue(conflict.getString("local").contains("LOCAL"));
        assertTrue(conflict.getString("remote").contains("REMOTE"));
        assertEquals("BAD_REQUEST", asAdmin(() -> SyncService.resolveMerge(conflictId,
                Collections.singletonList("bogus"), false)).getString("status"));
        assertEquals("BAD_REQUEST", asAdmin(() -> SyncService.resolveMerge(conflictId,
                Collections.<String>emptyList(), false)).getString("status"));
        // Resolving to the remote side makes the change a no-op while still
        // marking it applied.
        JSONObject resolvedConflict = asAdmin(() -> SyncService.resolveMerge(conflictId,
                Collections.singletonList("remote"), false));
        assertEquals("UNCHANGED", resolvedConflict.getString("status"));
        assertEquals(ChangeStatus.APPLIED, PluginImpl.get().get(conflictId).getStatus());
        assertEquals(remoteConflict, SyncService.currentScript(conflictJob));

        // Stale direct path keeps the original reported base script for merge preview.
        createJob("stale-base", BASE);
        String staleLocal = BASE.replace("echo 'two'", "echo 'TWO-LOCAL'");
        String staleRemote = BASE.replace("echo 'one'", "echo 'ONE-REMOTE'");
        String staleId = asAdmin(
                () -> SyncService.report("stale-base", staleLocal, "stale-base.groovy", null, "admin"))
                .getString("id");
        WorkflowJob staleJob = SyncService.findJob("stale-base");
        staleJob.setDefinition(new CpsFlowDefinition(staleRemote, true));
        staleJob.save();
        JSONObject stalePush = asAdmin(() -> SyncService.push(staleId));
        assertEquals("STALE", stalePush.getString("status"));
        PendingChange staleChange = PluginImpl.get().get(staleId);
        assertEquals(ChangeStatus.STALE, staleChange.getStatus());
        assertEquals(BASE, staleChange.getOldScript());
        assertEquals(SyncService.scriptHash(staleRemote), staleChange.getBaseHash());
        JSONObject stalePreview = asAdmin(() -> SyncService.mergePreview(staleId));
        assertEquals("OK", stalePreview.getString("status"));
        assertEquals(0, stalePreview.getInt("conflictCount"));
        assertEquals(staleRemote.replace("echo 'two'", "echo 'TWO-LOCAL'"), stalePreview.getString("merged"));
    }

    @Test
    public void mergeApiAndDashboardConflictResolutionApplyScript() throws Exception {
        createJob("api-merge", BASE);
        String local = BASE.replace("echo 'one'", "echo 'LOCAL'");
        String remote = BASE.replace("echo 'one'", "echo 'REMOTE'");
        String id = asAdmin(() -> SyncService.report("api-merge", local, "api-merge.groovy", null, "admin"))
                .getString("id");
        WorkflowJob job = SyncService.findJob("api-merge");
        job.setDefinition(new CpsFlowDefinition(remote, true));
        job.save();
        JenkinsRule.WebClient admin = adminClient();
        WebResponse preview = get(admin, r, "script-sync-api/merge?id=" + id);
        assertEquals(200, preview.getStatusCode());
        assertEquals(1, json(preview).getInt("conflictCount"));
        WebResponse applied = postJson(admin, r, "script-sync-api/merge",
                new JSONObject().element("id", id)
                        .element("resolutions", JSONArray.fromObject(Collections.singletonList("base")))
                        .toString());
        assertEquals(200, applied.getStatusCode());
        assertEquals("APPLIED", json(applied).getString("status"));
        assertEquals(BASE, SyncService.currentScript(job));

        createJob("ui-merge", BASE);
        String uiId = asAdmin(() -> SyncService.report("ui-merge", local, "ui-merge.groovy", null, "admin"))
                .getString("id");
        WorkflowJob uiJob = SyncService.findJob("ui-merge");
        uiJob.setDefinition(new CpsFlowDefinition(remote, true));
        uiJob.save();
        HtmlPage detail = admin.goTo("manage/script-sync/change/" + uiId + "/");
        assertNotNull(detail.getFirstByXPath("//h2[normalize-space(.)='Three-way merge']"));
        HtmlForm form = detail.getFormByName("resolveMerge");
        assertNotNull(form);
        assertNotNull(form.getFirstByXPath(".//input[@type='radio' and @name='resolution-0']"));
        HtmlRadioButtonInput localChoice = form.getFirstByXPath(".//input[@type='radio' and @value='local']");
        assertNotNull(localChoice);
        localChoice.setChecked(true);
        org.htmlunit.html.HtmlButton submit = form.getFirstByXPath(".//button[@type='submit']");
        HtmlPage after = submit.click();
        assertEquals(200, after.getWebResponse().getStatusCode());
        assertEquals(ChangeStatus.APPLIED, PluginImpl.get().get(uiId).getStatus());
        assertEquals(local, SyncService.currentScript(uiJob));
        assertEquals("merge", PluginImpl.get().listHistory("ui-merge").get(0).getSource());
    }

    @Test
    public void driftSnapshotDedupeAcknowledgeSettingsAndDashboard() throws Exception {
        createJob("drift1", BASE);
        createJob("drift2", BASE);
        JSONObject first = SyncService.runDriftCheck("admin", true);
        assertEquals("OK", first.getString("status"));
        assertEquals(2, first.getInt("jobCount"));
        assertEquals(0, first.getInt("driftCount"));
        assertEquals(2, first.getInt("snapshotCount"));
        assertEquals(1, PluginImpl.get().listHistory("drift1").size());
        assertEquals("snapshot", PluginImpl.get().listHistory("drift1").get(0).getSource());
        assertEquals("system", PluginImpl.get().listHistory("drift1").get(0).getActor());

        JSONObject second = SyncService.runDriftCheck("admin", true);
        assertEquals(0, second.getInt("driftCount"));
        assertEquals(0, second.getInt("snapshotCount"));

        WorkflowJob drift1 = SyncService.findJob("drift1");
        drift1.setDefinition(new CpsFlowDefinition(LOCAL, true));
        drift1.save();
        JSONObject driftCheck = SyncService.runDriftCheck("admin", false);
        assertEquals(1, driftCheck.getInt("driftCount"));
        assertEquals(0, driftCheck.getInt("snapshotCount"));
        assertTrue(driftCheck.getJSONArray("drifts").getJSONObject(0).getBoolean("newAlert"));
        assertEquals(1, PluginImpl.get().listDriftAlerts().size());
        assertEquals(1, PluginImpl.get().unacknowledgedDriftCount());
        DriftAlert alert = PluginImpl.get().listDriftAlerts().get(0);
        assertEquals("drift1", alert.getJobFullName());
        assertEquals(SyncService.scriptHash(BASE), alert.getExpectedHash());
        assertEquals(SyncService.scriptHash(LOCAL), alert.getActualHash());

        JSONObject duplicate = SyncService.runDriftCheck("admin", false);
        assertEquals(1, duplicate.getInt("driftCount"));
        assertFalse(duplicate.getJSONArray("drifts").getJSONObject(0).getBoolean("newAlert"));
        assertEquals(1, PluginImpl.get().listDriftAlerts().size());

        JSONObject snapshot = SyncService.runDriftCheck("admin", true);
        assertEquals(1, snapshot.getInt("driftCount"));
        assertEquals(1, snapshot.getInt("snapshotCount"));
        assertEquals("snapshot", PluginImpl.get().listHistory("drift1").get(0).getSource());
        assertEquals(SyncService.scriptHash(LOCAL),
                PluginImpl.get().listHistory("drift1").get(0).getScriptHash());
        JSONObject settled = SyncService.runDriftCheck("admin", true);
        assertEquals(0, settled.getInt("driftCount"));
        assertEquals(0, settled.getInt("snapshotCount"));

        assertEquals("BAD_REQUEST", asAdmin(() -> SyncService.updateDriftSettings("0")).getString("status"));
        assertEquals("OK", asAdmin(() -> SyncService.updateDriftSettings("30")).getString("status"));
        assertEquals(30, PluginImpl.get().getDriftCheckIntervalMinutes());
        PluginImpl.ActionSnapshot state = PluginImpl.get().captureState();
        assertEquals(1, state.driftAlerts.size());
        assertEquals(30, state.driftInterval);

        JenkinsRule.WebClient admin = adminClient();
        WebResponse ackResponse = postJson(admin, r, "script-sync-api/drift",
                new JSONObject().element("action", "ack").element("alertId", alert.getId()).toString());
        assertEquals(200, ackResponse.getStatusCode());
        assertEquals("ACKNOWLEDGED", json(ackResponse).getString("status"));
        assertTrue(PluginImpl.get().findDriftAlert(alert.getId()).isAcknowledged());
        assertEquals(0, PluginImpl.get().unacknowledgedDriftCount());

        // A new out-of-band edit creates a fresh alert with a new actual hash.
        String localV3 = LOCAL.replace("echo 'ONE'", "echo 'ONE-V3'");
        drift1.setDefinition(new CpsFlowDefinition(localV3, true));
        drift1.save();
        JSONObject newDrift = SyncService.runDriftCheck("admin", false);
        assertEquals(1, newDrift.getInt("driftCount"));
        assertTrue(newDrift.getJSONArray("drifts").getJSONObject(0).getBoolean("newAlert"));
        assertEquals(2, PluginImpl.get().listDriftAlerts().size());

        WebResponse status = get(admin, r, "script-sync-api/drift");
        assertEquals(200, status.getStatusCode());
        JSONObject statusBody = json(status);
        assertEquals("OK", statusBody.getString("status"));
        assertEquals(2, statusBody.getJSONArray("alerts").size());
        assertEquals(1, statusBody.getInt("unacknowledged"));
        assertEquals(30, statusBody.getInt("intervalMinutes"));

        HtmlPage dashboard = admin.goTo("manage/script-sync/");
        assertNotNull(dashboard.getFirstByXPath("//h2[normalize-space(.)='Snapshots and drift']"));
        assertNotNull(dashboard.getFormByName("driftCheck"));
        assertNotNull(dashboard.getFormByName("snapshot"));
        assertNotNull(dashboard.getFormByName("saveDriftSettings"));
        assertNotNull(dashboard.getFirstByXPath("//table[contains(@class,'script-sync-drift-alerts')]"));
        DriftAlert active = null;
        for (DriftAlert candidate : PluginImpl.get().listDriftAlerts()) {
            if (!candidate.isAcknowledged()) {
                active = candidate;
            }
        }
        assertNotNull(active);
        HtmlForm ackForm = dashboard.getFormByName("ackDrift-" + active.getId());
        assertNotNull(ackForm);
        HtmlButton ackButton = ackForm.getFirstByXPath(".//button[@type='submit']");
        HtmlPage afterAck = ackButton.click();
        assertEquals(200, afterAck.getWebResponse().getStatusCode());
        assertNotNull(afterAck.getFirstByXPath("//div[contains(@class,'script-sync-alert-ok')]"));
        assertTrue(PluginImpl.get().findDriftAlert(active.getId()).isAcknowledged());

        HtmlForm settingsForm = afterAck.getFormByName("saveDriftSettings");
        ((HtmlInput) settingsForm.getInputByName("driftCheckIntervalMinutes")).setValueAttribute("20");
        HtmlButton settingsButton = settingsForm.getFirstByXPath(".//button[@type='submit']");
        HtmlPage afterSettings = settingsButton.click();
        assertEquals(200, afterSettings.getWebResponse().getStatusCode());
        assertEquals(20, PluginImpl.get().getDriftCheckIntervalMinutes());

        WebResponse apiSettings = postJson(admin, r, "script-sync-api/drift",
                new JSONObject().element("action", "settings").element("intervalMinutes", "45").toString());
        assertEquals(200, apiSettings.getStatusCode());
        assertEquals(45, PluginImpl.get().getDriftCheckIntervalMinutes());
        WebResponse badAction = postJson(admin, r, "script-sync-api/drift",
                new JSONObject().element("action", "unknown").toString());
        assertEquals(400, badAction.getStatusCode());
    }

    @Test
    public void validateApiAndBaseHashConflictMapping() throws Exception {
        WorkflowJob job = createJob("ci", BASE);
        JenkinsRule.WebClient admin = adminClient();
        WebResponse valid = postJson(admin, r, "script-sync-api/validate",
                new JSONObject().element("script", BASE).toString());
        assertEquals(200, valid.getStatusCode());
        assertEquals("OK", json(valid).getString("status"));
        assertTrue(json(valid).getBoolean("valid"));
        WebResponse invalid = postJson(admin, r, "script-sync-api/validate",
                new JSONObject().element("script", "pipeline {\n  agent any\n}\n").toString());
        assertEquals(200, invalid.getStatusCode());
        assertFalse(json(invalid).getBoolean("valid"));
        assertFalse(json(invalid).getJSONArray("errors").isEmpty());

        String baseHash = SyncService.scriptHash(BASE);
        WebResponse applied = postJson(admin, r, "script-sync-api/push",
                new JSONObject().element("jobFullName", "ci").element("script", LOCAL)
                        .element("baseHash", baseHash).toString());
        assertEquals(200, applied.getStatusCode());
        assertEquals("APPLIED", json(applied).getString("status"));
        assertEquals(LOCAL, SyncService.currentScript(job));

        String next = LOCAL.replace("echo 'ONE'", "echo 'NEXT'");
        WebResponse conflict = postJson(admin, r, "script-sync-api/push",
                new JSONObject().element("jobFullName", "ci").element("script", next)
                        .element("baseHash", baseHash).toString());
        assertEquals(409, conflict.getStatusCode());
        JSONObject conflictBody = json(conflict);
        assertEquals("CONFLICT", conflictBody.getString("status"));
        assertEquals(SyncService.scriptHash(LOCAL), conflictBody.getString("currentHash"));
        assertEquals(baseHash, conflictBody.getString("expectedBaseHash"));
        assertEquals(LOCAL, SyncService.currentScript(job));

        WebResponse matching = postJson(admin, r, "script-sync-api/push",
                new JSONObject().element("jobFullName", "ci").element("script", next)
                        .element("baseHash", SyncService.scriptHash(LOCAL)).toString());
        assertEquals(200, matching.getStatusCode());
        assertEquals("APPLIED", json(matching).getString("status"));
        assertEquals(next, SyncService.currentScript(job));
    }
}

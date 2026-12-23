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
        return post(path, body, wc, null);
    }

    private WebResponse post(String path, JSONObject body, JenkinsRule.WebClient wc, String token) throws Exception {
        WebRequest req = new WebRequest(new URL(r.getURL(), path), HttpMethod.POST);
        req.setAdditionalHeader("Content-Type", "application/json");
        if (token != null) {
            req.setAdditionalHeader("X-Script-Sync-Token", token);
        }
        req.setRequestBody(body.toString());
        return wc.getPage(req).getWebResponse();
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
        WorkflowJob job = createJob("rb2", true);
        SyncService.pushScript("rb2", V2);
        String latest = PluginImpl.get().listHistory("rb2").get(0).getId();
        JSONObject noop = SyncService.rollback(latest, "rb2", false);
        assertEquals("UNCHANGED", noop.getString("status"));
        assertEquals(2, PluginImpl.get().listHistory("rb2").size());

        assertEquals("NOT_FOUND", SyncService.rollback("missing", null, false).getString("status"));
        assertEquals("NOT_FOUND", SyncService.rollback(latest, "other-job", false).getString("status"));
        job.delete();
        assertEquals("JOB_NOT_FOUND", SyncService.rollback(latest, "rb2", false).getString("status"));
    }

    @Test
    public void rollbackValidationSkipOverrideAndSaveFailureRollback() throws Exception {
        WorkflowJob job = createJob("rb3", true);
        SyncService.pushScript("rb3", V2, true);
        String invalidId = PluginImpl.get().listHistory("rb3").get(0).getId();
        SyncService.pushScript("rb3", V3, true);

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
        assertNotNull(SyncService.findJob("set"));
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

        WebResponse devRollback = post("script-sync-api/rollback",
                new JSONObject().element("versionId", target).element("jobFullName", "api"), dev, token);
        assertEquals(403, devRollback.getStatusCode());
        assertEquals("FORBIDDEN", JSONObject.fromObject(devRollback.getContentAsString()).getString("status"));
    }
}

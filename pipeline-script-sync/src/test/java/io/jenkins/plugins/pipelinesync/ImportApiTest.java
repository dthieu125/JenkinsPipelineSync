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

    private String enrollToken() {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        return SyncAuthService.enroll(code, "pc-import", "127.0.0.1").getString("token");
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
        String token = enrollToken();
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        WebRequest req = new WebRequest(new URL(r.getURL(), "script-sync-api/import"), HttpMethod.POST);
        req.setAdditionalHeader("X-Script-Sync-Token", token);
        req.setRequestBody(new JSONObject().element("jobFullName", "x").element("script", UPDATED).toString());
        WebResponse noType = wc.getPage(req).getWebResponse();
        assertEquals(403, noType.getStatusCode());

        WebRequest wrongType = new WebRequest(new URL(r.getURL(), "script-sync-api/import"), HttpMethod.POST);
        wrongType.setAdditionalHeader("Content-Type", "text/plain");
        wrongType.setRequestBody("{}");
        assertEquals(415, admin().getPage(wrongType).getWebResponse().getStatusCode());
    }
}

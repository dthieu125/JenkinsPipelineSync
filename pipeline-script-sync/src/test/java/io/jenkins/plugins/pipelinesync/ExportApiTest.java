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

    private String deviceToken() throws Exception {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        return SyncAuthService.enroll(code, "pc-export", "127.0.0.1").getString("token");
    }

    private WebResponse get(JenkinsRule.WebClient wc, String path) throws Exception {
        return get(wc, path, null);
    }

    private WebResponse get(JenkinsRule.WebClient wc, String path, String token) throws Exception {
        WebRequest req = new WebRequest(new URL(r.getURL(), path), HttpMethod.GET);
        if (token != null) {
            req.setAdditionalHeader("X-Script-Sync-Token", token);
        }
        return wc.getPage(req).getWebResponse();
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
        assertFalse(body1.get("nextCursor") instanceof net.sf.json.JSONNull);

        WebResponse page2 = get(admin, "script-sync-api/export?limit=1&cursor="
                + java.net.URLEncoder.encode(body1.getString("nextCursor"), "UTF-8"));
        JSONObject body2 = JSONObject.fromObject(page2.getContentAsString());
        assertEquals("z-job", body2.getJSONArray("jobs").getJSONObject(0).getString("jobFullName"));
        assertTrue(body2.get("nextCursor") instanceof net.sf.json.JSONNull);
    }

    @Test
    public void invalidLimitAndCursorAreBadRequests() throws Exception {
        assertEquals(400, get(admin(), "script-sync-api/export?limit=0").getStatusCode());
        assertEquals(400, get(admin(), "script-sync-api/export?limit=abc").getStatusCode());
        assertEquals(400, get(admin(), "script-sync-api/export?cursor=***").getStatusCode());
    }

    @Test
    public void deviceTokenIsForbiddenFromExport() throws Exception {
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        WebResponse response = get(wc, "script-sync-api/export", deviceToken());
        assertEquals(403, response.getStatusCode());
        assertEquals("FORBIDDEN", JSONObject.fromObject(response.getContentAsString()).getString("status"));
    }

    @Test
    public void apiMapsValidationFailedTo422AndErrorTo500() throws Exception {
        assertEquals(422, ScriptSyncApi.statusCodeFor(new JSONObject().element("status", "VALIDATION_FAILED")));
        assertEquals(500, ScriptSyncApi.statusCodeFor(new JSONObject().element("status", "ERROR")));
    }
}

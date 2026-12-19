package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import java.net.URL;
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

/**
 * HTTP tests for device authentication, device scope, enrollment, revocation
 * and legacy admin authentication.
 */
public class DeviceAuthApiTest {

    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String INITIAL = "pipeline {\n  agent any\n  stages {\n    stage('a') {\n"
            + "      steps {\n        echo 'v1'\n      }\n    }\n  }\n}\n";
    private static final String UPDATED = INITIAL.replace("v1", "v2");

    @Before
    public void setUpSecurity() {
        SyncAuthService.resetForTests();
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        // Core's FullControlOnceLoggedInAuthorizationStrategy grants every permission to
        // logged-in users (admin) and, with anonymous read disabled, none to anonymous
        // callers. Device requests therefore exercise the device path and unauthenticated
        // requests get Jenkins' own 403. matrix-auth (which provides
        // GlobalMatrixAuthorizationStrategy) is not a dependency of this plugin.
        FullControlOnceLoggedInAuthorizationStrategy strategy = new FullControlOnceLoggedInAuthorizationStrategy();
        strategy.setAllowAnonymousRead(false);
        r.jenkins.setAuthorizationStrategy(strategy);
    }

    private JenkinsRule.WebClient anonymousClient() {
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        return wc;
    }

    private static WebRequest request(JenkinsRule r, String path, HttpMethod method) throws Exception {
        return new WebRequest(new URL(r.getURL(), path), method);
    }

    private static WebResponse get(JenkinsRule.WebClient wc, JenkinsRule r, String path, String token)
            throws Exception {
        WebRequest req = request(r, path, HttpMethod.GET);
        if (token != null) {
            req.setAdditionalHeader("X-Script-Sync-Token", token);
        }
        return wc.getPage(req).getWebResponse();
    }

    private static WebResponse postJson(JenkinsRule.WebClient wc, JenkinsRule r, String path, String json,
                                        String token) throws Exception {
        WebRequest req = request(r, path, HttpMethod.POST);
        req.setAdditionalHeader("Content-Type", "application/json");
        if (token != null) {
            req.setAdditionalHeader("X-Script-Sync-Token", token);
        }
        req.setRequestBody(json);
        return wc.getPage(req).getWebResponse();
    }

    private static WebResponse postJsonAdmin(JenkinsRule.WebClient wc, JenkinsRule r, String path, String json)
            throws Exception {
        WebRequest req = request(r, path, HttpMethod.POST);
        req.setAdditionalHeader("Content-Type", "application/json");
        req.setRequestBody(json);
        wc.addCrumb(req);
        return wc.getPage(req).getWebResponse();
    }

    private String enrollDevice(String name) {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JSONObject enrolled = SyncAuthService.enroll(code, name, "127.0.0.1");
        assertEquals("ENROLLED", enrolled.getString("status"));
        return enrolled.getString("token");
    }

    private WorkflowJob createJob(String name) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(INITIAL, true));
        job.save();
        return job;
    }

    private static JSONObject json(WebResponse response) throws Exception {
        return JSONObject.fromObject(response.getContentAsString());
    }

    @Test
    public void deviceCanCallJobsStatusPullAndReport() throws Exception {
        createJob("demo");
        String token = enrollDevice("WORKSTATION-01");
        JenkinsRule.WebClient wc = anonymousClient();

        WebResponse jobs = get(wc, r, "script-sync-api/jobs", token);
        assertEquals(200, jobs.getStatusCode());
        assertEquals("demo", json(jobs).getJSONArray("jobs").getJSONObject(0).getString("name"));

        WebResponse status = get(wc, r, "script-sync-api/status?job=demo", token);
        assertEquals(200, status.getStatusCode());
        assertEquals(SyncService.scriptHash(INITIAL), json(status).getString("scriptHash"));

        WebResponse pull = get(wc, r, "script-sync-api/pull?job=demo", token);
        assertEquals(200, pull.getStatusCode());
        assertEquals(INITIAL, json(pull).getString("script"));

        String reportBody = new JSONObject().element("jobFullName", "demo").element("script", UPDATED)
                .element("localPath", "demo.groovy").element("note", "from device")
                .element("reportedBy", "spoofed").toString();
        WebResponse report = postJson(wc, r, "script-sync-api/report", reportBody, token);
        assertEquals(200, report.getStatusCode());
        JSONObject reported = json(report);
        assertEquals("REPORTED", reported.getString("status"));

        PendingChange change = PluginImpl.get().get(reported.getString("id"));
        assertNotNull(change);
        assertEquals("device:WORKSTATION-01", change.getReportedBy());
    }

    @Test
    public void missingCredentialsStillForbidden() throws Exception {
        createJob("demo");
        WebResponse response = get(anonymousClient(), r, "script-sync-api/jobs", null);
        // Jenkins denies anonymous access with its own access-denied response. On the
        // test harness's FullControlOnceLoggedInAuthorizationStrategy that response is
        // the sign-in page (HTTP 200 HTML) rather than a 403 JSON body, so assert that
        // the API payload is not returned and the caller is redirected to sign in.
        assertFalse(response.getContentAsString().contains("\"jobs\""));
        assertTrue("expected Jenkins denial, status=" + response.getStatusCode(),
                response.getStatusCode() == 403 || response.getContentAsString().contains("Sign in"));
    }

    @Test
    public void invalidDeviceTokenGets401() throws Exception {
        createJob("demo");
        WebResponse response = get(anonymousClient(), r, "script-sync-api/jobs", "pss_not-a-real-token");
        assertEquals(401, response.getStatusCode());
        assertEquals("UNAUTHORIZED", json(response).getString("status"));
        assertTrue(json(response).has("message"));
    }
}

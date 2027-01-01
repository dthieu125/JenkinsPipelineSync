package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import hudson.scm.NullSCM;
import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import hudson.security.csrf.DefaultCrumbIssuer;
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
        assertEquals("nosniff", jobs.getResponseHeaderValue("X-Content-Type-Options"));
        assertTrue(jobs.getResponseHeaderValue("Cache-Control").contains("no-store"));

        WebResponse status = get(wc, r, "script-sync-api/status?job=demo", token);
        assertEquals(200, status.getStatusCode());
        assertEquals(SyncService.scriptHash(INITIAL), json(status).getString("scriptHash"));

        WebResponse pull = get(wc, r, "script-sync-api/pull?job=demo", token);
        assertEquals(200, pull.getStatusCode());
        assertEquals(INITIAL, json(pull).getString("script"));
        String hash = json(pull).getString("scriptHash");
        JSONObject same = json(get(wc, r, "script-sync-api/pull?job=demo&ifHash=" + hash, token));
        assertTrue(same.getBoolean("unchanged"));
        assertEquals(hash, same.getString("scriptHash"));
        assertFalse(same.has("script"));
        assertEquals(INITIAL, json(get(wc, r, "script-sync-api/pull?job=demo&ifHash=old", token)).getString("script"));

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

        WebResponse post = postJson(anonymousClient(), r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "demo").element("script", UPDATED).toString(), null);
        assertTrue("expected Jenkins denial, status=" + post.getStatusCode(),
                post.getStatusCode() == 403 || post.getContentAsString().contains("Sign in"));
        assertEquals(0, PluginImpl.get().pendingCount());
    }

    @Test
    public void invalidDeviceTokenGets401() throws Exception {
        createJob("demo");
        WebResponse response = get(anonymousClient(), r, "script-sync-api/jobs", "pss_not-a-real-token");
        assertEquals(401, response.getStatusCode());
        assertEquals("UNAUTHORIZED", json(response).getString("status"));
        assertTrue(json(response).has("message"));
    }

    @Test
    public void deviceCannotPushDismissOrRevoke() throws Exception {
        WorkflowJob job = createJob("demo");
        String token = enrollDevice("WORKSTATION-01");
        String changeId = SyncService.report("demo", UPDATED, "demo.groovy", null, "admin").getString("id");
        String deviceId = PluginImpl.get().listDevices().get(0).getId();
        JenkinsRule.WebClient wc = anonymousClient();

        WebResponse push = postJson(wc, r, "script-sync-api/push",
                new JSONObject().element("id", changeId).toString(), token);
        assertEquals(403, push.getStatusCode());
        assertEquals("FORBIDDEN", json(push).getString("status"));
        assertTrue(json(push).getString("message").toLowerCase().contains("device"));

        WebResponse dismiss = postJson(wc, r, "script-sync-api/dismiss",
                new JSONObject().element("id", changeId).toString(), token);
        assertEquals(403, dismiss.getStatusCode());
        assertEquals("FORBIDDEN", json(dismiss).getString("status"));

        WebResponse revoke = postJson(wc, r, "script-sync-api/revoke",
                new JSONObject().element("deviceId", deviceId).toString(), token);
        assertEquals(403, revoke.getStatusCode());
        assertEquals("FORBIDDEN", json(revoke).getString("status"));

        assertEquals(ChangeStatus.PENDING, PluginImpl.get().get(changeId).getStatus());
        assertFalse(PluginImpl.get().findDevice(deviceId).isRevoked());
        assertEquals(INITIAL, SyncService.currentScript(job));
    }

    @Test
    public void deviceReportOfSameScriptDoesNotOverwriteAdminAttribution() throws Exception {
        createJob("demo");
        String token = enrollDevice("WORKSTATION-01");
        JSONObject adminReport = SyncService.report("demo", UPDATED, "C:/admin/demo.groovy", "admin note", "admin");
        String changeId = adminReport.getString("id");
        PendingChange original = PluginImpl.get().get(changeId);
        long reportedAt = original.getReportedAt();
        long updatedAt = original.getUpdatedAt();

        WebResponse deviceReport = postJson(anonymousClient(), r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "demo").element("script", UPDATED)
                        .element("localPath", "C:/device/demo.groovy").element("note", "device note").toString(),
                token);
        assertEquals(200, deviceReport.getStatusCode());
        JSONObject body = json(deviceReport);
        assertEquals("REPORTED", body.getString("status"));
        assertEquals(changeId, body.getString("id"));
        assertFalse(body.getBoolean("created"));

        PendingChange after = PluginImpl.get().get(changeId);
        assertEquals("admin", after.getReportedBy());
        assertEquals("C:/admin/demo.groovy", after.getLocalPath());
        assertEquals("admin note", after.getNote());
        assertEquals(reportedAt, after.getReportedAt());
        assertEquals(updatedAt, after.getUpdatedAt());
        assertEquals(ChangeStatus.PENDING, after.getStatus());
        assertEquals(1, PluginImpl.get().listActionableForJob("demo").size());
        assertEquals(1, PluginImpl.get().pendingCount());
    }

    @Test
    public void deviceGets404ForMissingJobAnd409ForNonInlineJob() throws Exception {
        String token = enrollDevice("WORKSTATION-01");
        JenkinsRule.WebClient wc = anonymousClient();

        WebResponse missingStatus = get(wc, r, "script-sync-api/status?job=missing", token);
        assertEquals(404, missingStatus.getStatusCode());
        assertEquals("JOB_NOT_FOUND", json(missingStatus).getString("status"));

        WebResponse missingPull = get(wc, r, "script-sync-api/pull?job=missing", token);
        assertEquals(404, missingPull.getStatusCode());
        assertEquals("JOB_NOT_FOUND", json(missingPull).getString("status"));

        WorkflowJob job = r.createProject(WorkflowJob.class, "scm-job");
        job.setDefinition(new CpsScmFlowDefinition(new NullSCM(), "Jenkinsfile"));
        job.save();

        WebResponse pull = get(wc, r, "script-sync-api/pull?job=scm-job", token);
        assertEquals(409, pull.getStatusCode());
        assertEquals("UNSUPPORTED", json(pull).getString("status"));

        WebResponse status = get(wc, r, "script-sync-api/status?job=scm-job", token);
        assertEquals(200, status.getStatusCode());
        assertEquals("scm", json(status).getString("definitionType"));
    }

    @Test
    public void adminCanRevokeDeviceThroughApi() throws Exception {
        String token = enrollDevice("WORKSTATION-01");
        String deviceId = PluginImpl.get().listDevices().get(0).getId();
        JenkinsRule.WebClient admin = r.createWebClient();
        admin.setThrowExceptionOnFailingStatusCode(false);
        admin.login("admin");

        WebResponse revoke = postJsonAdmin(admin, r, "script-sync-api/revoke",
                new JSONObject().element("deviceId", deviceId).toString());
        assertEquals(200, revoke.getStatusCode());
        JSONObject body = json(revoke);
        assertEquals("REVOKED", body.getString("status"));
        assertEquals(deviceId, body.getString("deviceId"));
        assertFalse(body.getBoolean("alreadyRevoked"));
        assertEquals(401, get(anonymousClient(), r, "script-sync-api/jobs", token).getStatusCode());

        WebResponse again = postJsonAdmin(admin, r, "script-sync-api/revoke",
                new JSONObject().element("deviceId", deviceId).toString());
        assertEquals(200, again.getStatusCode());
        assertTrue(json(again).getBoolean("alreadyRevoked"));

        WebResponse unknown = postJsonAdmin(admin, r, "script-sync-api/revoke",
                new JSONObject().element("deviceId", "missing-device").toString());
        assertEquals(404, unknown.getStatusCode());
        assertEquals("DEVICE_NOT_FOUND", json(unknown).getString("status"));

        WebResponse blank = postJsonAdmin(admin, r, "script-sync-api/revoke", "{}");
        assertEquals(400, blank.getStatusCode());
        assertEquals("BAD_REQUEST", json(blank).getString("status"));
    }

    @Test
    public void enrollEndpointIsUnauthenticatedOneTimeAndNoStore() throws Exception {
        createJob("demo");
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JenkinsRule.WebClient wc = anonymousClient();

        WebResponse enrolled = postJson(wc, r, "script-sync-api/enroll",
                new JSONObject().element("code", code).element("deviceName", "WORKSTATION-01").toString(),
                null);
        assertEquals(200, enrolled.getStatusCode());
        JSONObject body = json(enrolled);
        assertEquals("ENROLLED", body.getString("status"));
        String token = body.getString("token");
        assertTrue(token.startsWith("pss_"));
        assertEquals(47, token.length());
        assertNotNull(body.getString("deviceId"));
        assertEquals("WORKSTATION-01", body.getString("deviceName"));
        assertTrue(body.getLong("createdAt") > 0);
        String cacheControl = enrolled.getResponseHeaderValue("Cache-Control");
        assertNotNull(cacheControl);
        assertTrue(cacheControl.contains("no-store"));
        assertEquals("nosniff", enrolled.getResponseHeaderValue("X-Content-Type-Options"));

        // The token returned here immediately authorizes a device request.
        assertEquals(200, get(wc, r, "script-sync-api/jobs", token).getStatusCode());

        WebResponse reused = postJson(wc, r, "script-sync-api/enroll",
                new JSONObject().element("code", code).element("deviceName", "WORKSTATION-02").toString(),
                null);
        assertEquals(401, reused.getStatusCode());
        assertEquals("INVALID_CODE", json(reused).getString("status"));
        assertTrue(reused.getResponseHeaderValue("Cache-Control").contains("no-store"));

        WebResponse badName = postJson(wc, r, "script-sync-api/enroll",
                new JSONObject().element("code", code).element("deviceName", "   ").toString(), null);
        assertEquals(400, badName.getStatusCode());
        assertEquals("BAD_REQUEST", json(badName).getString("status"));

        WebResponse shortCode = postJson(wc, r, "script-sync-api/enroll",
                new JSONObject().element("code", "short").element("deviceName", "DEV").toString(), null);
        assertEquals(400, shortCode.getStatusCode());
        assertEquals("BAD_REQUEST", json(shortCode).getString("status"));

        WebResponse missing = postJson(wc, r, "script-sync-api/enroll", "{}", null);
        assertEquals(400, missing.getStatusCode());
        assertEquals("BAD_REQUEST", json(missing).getString("status"));
    }

    @Test
    public void enrollThrottleReturns429WithRetryAfter() throws Exception {
        JenkinsRule.WebClient wc = anonymousClient();
        String wrong = "AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG-HHHH";
        for (int i = 0; i < SyncAuthService.MAX_ENROLLMENT_FAILURES; i++) {
            WebResponse attempt = postJson(wc, r, "script-sync-api/enroll",
                    new JSONObject().element("code", wrong).element("deviceName", "DEV").toString(), null);
            assertEquals(401, attempt.getStatusCode());
        }
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        WebResponse throttled = postJson(wc, r, "script-sync-api/enroll",
                new JSONObject().element("code", code).element("deviceName", "DEV").toString(), null);
        assertEquals(429, throttled.getStatusCode());
        assertEquals("TOO_MANY_ATTEMPTS", json(throttled).getString("status"));
        String retryAfter = throttled.getResponseHeaderValue("Retry-After");
        assertNotNull(retryAfter);
        long seconds = Long.parseLong(retryAfter);
        assertTrue(seconds >= 1L && seconds <= 60L);
    }

    @Test
    public void legacyAdminBasicPasswordAndApiTokenStillWork() throws Exception {
        WorkflowJob job = createJob("demo");
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        String deviceToken = SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1").getString("token");

        JenkinsRule.WebClient basic = r.createWebClient();
        basic.setThrowExceptionOnFailingStatusCode(false);
        basic.withBasicCredentials("admin", "admin");
        assertEquals(200, get(basic, r, "script-sync-api/jobs", null).getStatusCode());
        WebResponse reported = postJson(basic, r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "demo").element("script", UPDATED)
                        .element("localPath", "demo.groovy").element("note", "legacy")
                        .element("reportedBy", "spoofed").toString(), null);
        assertEquals(200, reported.getStatusCode());
        String changeId = json(reported).getString("id");
        // reportedBy comes from the authenticated admin, never the request body.
        assertEquals("admin", PluginImpl.get().get(changeId).getReportedBy());

        JenkinsRule.WebClient apiToken = r.createWebClient();
        apiToken.setThrowExceptionOnFailingStatusCode(false);
        apiToken.withBasicApiToken("admin");
        WebResponse pushed = postJson(apiToken, r, "script-sync-api/push",
                new JSONObject().element("id", changeId).toString(), null);
        assertEquals(200, pushed.getStatusCode());
        assertEquals("APPLIED", json(pushed).getString("status"));
        assertEquals(UPDATED, SyncService.currentScript(job));

        WebResponse secondReport = postJson(apiToken, r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "demo").element("script", INITIAL).toString(), null);
        assertEquals(200, secondReport.getStatusCode());
        WebResponse dismissed = postJson(apiToken, r, "script-sync-api/dismiss",
                new JSONObject().element("id", json(secondReport).getString("id")).toString(), null);
        assertEquals(200, dismissed.getStatusCode());
        assertEquals("DISMISSED", json(dismissed).getString("status"));

        // Device token path is still valid and distinct.
        assertEquals(200, get(anonymousClient(), r, "script-sync-api/jobs", deviceToken).getStatusCode());
    }

    @Test
    public void adminWinsWhenBothAdminAndDeviceHeadersPresent() throws Exception {
        createJob("demo");
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        String deviceToken = SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1").getString("token");
        SyncAuthService.revoke(PluginImpl.get().listDevices().get(0).getId(), "admin");

        JenkinsRule.WebClient admin = r.createWebClient();
        admin.setThrowExceptionOnFailingStatusCode(false);
        admin.withBasicApiToken("admin");
        WebRequest req = request(r, "script-sync-api/jobs", HttpMethod.GET);
        req.setAdditionalHeader("X-Script-Sync-Token", deviceToken);
        WebResponse response = admin.getPage(req).getWebResponse();
        assertEquals(200, response.getStatusCode());
        assertEquals("demo", json(response).getJSONArray("jobs").getJSONObject(0).getString("name"));
    }

    @Test
    public void enrollWorksWithoutLoginWhenCsrfIsEnabled() throws Exception {
        r.jenkins.setCrumbIssuer(new DefaultCrumbIssuer(false));
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        WebResponse response = postJson(anonymousClient(), r, "script-sync-api/enroll",
                new JSONObject().element("code", code).element("deviceName", "CSRF-DEVICE").toString(), null);
        assertEquals(200, response.getStatusCode());
        assertEquals("ENROLLED", json(response).getString("status"));
    }

    @Test
    public void enrollRejectsMalformedJsonWrongContentTypeAndOversizedBody() throws Exception {
        JenkinsRule.WebClient wc = anonymousClient();
        WebRequest malformed = request(r, "script-sync-api/enroll", HttpMethod.POST);
        malformed.setAdditionalHeader("Content-Type", "application/json");
        malformed.setRequestBody("{not json");
        WebResponse malformedResponse = wc.getPage(malformed).getWebResponse();
        assertEquals(400, malformedResponse.getStatusCode());
        assertEquals("BAD_REQUEST", json(malformedResponse).getString("status"));

        WebRequest formPost = request(r, "script-sync-api/enroll", HttpMethod.POST);
        formPost.setAdditionalHeader("Content-Type", "application/x-www-form-urlencoded");
        formPost.setRequestBody("code=x&deviceName=y");
        WebResponse formResponse = wc.getPage(formPost).getWebResponse();
        assertEquals(415, formResponse.getStatusCode());
        assertEquals("UNSUPPORTED_MEDIA_TYPE", json(formResponse).getString("status"));
        assertTrue(formResponse.getResponseHeaderValue("Cache-Control").contains("no-store"));

        WebRequest missingType = request(r, "script-sync-api/enroll", HttpMethod.POST);
        missingType.setRequestBody("{\"code\":\"x\",\"deviceName\":\"y\"}");
        WebResponse missingTypeResponse = wc.getPage(missingType).getWebResponse();
        assertEquals(415, missingTypeResponse.getStatusCode());
        assertEquals("UNSUPPORTED_MEDIA_TYPE", json(missingTypeResponse).getString("status"));

        StringBuilder huge = new StringBuilder();
        huge.append("{\"code\":\"");
        while (huge.length() < SyncService.MAX_REQUEST_BODY_BYTES + 100) {
            huge.append("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA");
        }
        huge.append("\"}");
        WebRequest oversized = request(r, "script-sync-api/enroll", HttpMethod.POST);
        oversized.setAdditionalHeader("Content-Type", "application/json");
        oversized.setRequestBody(huge.toString());
        WebResponse oversizedResponse = wc.getPage(oversized).getWebResponse();
        assertEquals(413, oversizedResponse.getStatusCode());
        assertEquals("TOO_LARGE", json(oversizedResponse).getString("status"));
    }
}

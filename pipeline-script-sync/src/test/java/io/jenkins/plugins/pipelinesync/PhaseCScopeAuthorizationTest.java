package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import hudson.model.Item;
import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import java.net.URL;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.htmlunit.html.HtmlElement;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlInput;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.MockFolder;

/** Phase C 2.2.0 tests for scoped devices, non-admin item permissions and scope UI/API. */
public class PhaseCScopeAuthorizationTest {

    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String INITIAL = "pipeline {\n  agent any\n  stages {\n    stage('a') {\n"
            + "      steps {\n        echo 'v1'\n      }\n    }\n  }\n}\n";
    private static final String UPDATED = INITIAL.replace("v1", "v2");

    @Before
    public void setUpSecurity() {
        SyncAuthService.resetForTests();
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        FullControlOnceLoggedInAuthorizationStrategy strategy = new FullControlOnceLoggedInAuthorizationStrategy();
        strategy.setAllowAnonymousRead(false);
        r.jenkins.setAuthorizationStrategy(strategy);
    }

    private JenkinsRule.WebClient client() throws Exception {
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        return wc;
    }

    private JenkinsRule.WebClient adminClient() throws Exception {
        JenkinsRule.WebClient wc = client();
        wc.login("admin");
        return wc;
    }

    private WorkflowJob createJob(MockFolder folder, String name) throws Exception {
        WorkflowJob job = folder.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(INITIAL, true));
        job.save();
        return job;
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

    private static JSONObject json(WebResponse response) throws Exception {
        return JSONObject.fromObject(response.getContentAsString());
    }

    private String enrollScoped(String name, String scope) {
        JSONObject created = SyncAuthService.createEnrollmentCode("admin", scope);
        assertEquals("OK", created.getString("status"));
        JSONObject enrolled = SyncAuthService.enroll(created.getString("code"), name, "127.0.0.1");
        assertEquals("ENROLLED", enrolled.getString("status"));
        assertEquals(ScopeMatcher.display(ScopeMatcher.parse(scope)), enrolled.getString("scopes"));
        return enrolled.getString("token");
    }

    @Test
    public void scopedDeviceOnlySeesAndMutatesInScopeJobs() throws Exception {
        MockFolder teamA = r.createFolder("team-a");
        createJob(teamA, "job1");
        MockFolder teamB = r.createFolder("team-b");
        createJob(teamB, "job2");

        String token = enrollScoped("WORKSTATION-01", "team-a");
        SyncDevice device = PluginImpl.get().listDevices().get(0);
        assertEquals(java.util.Arrays.asList("team-a"), device.getScopes());
        assertEquals("team-a", device.getScopeDisplay());

        JenkinsRule.WebClient anon = client();
        WebResponse jobs = get(anon, r, "script-sync-api/jobs", token);
        assertEquals(200, jobs.getStatusCode());
        JSONObject jobsBody = json(jobs);
        assertEquals("team-a", jobsBody.getString("scope"));
        assertEquals(1, jobsBody.getJSONArray("jobs").size());
        assertEquals("team-a/job1", jobsBody.getJSONArray("jobs").getJSONObject(0).getString("name"));

        WebResponse statusDenied = get(anon, r, "script-sync-api/status?job=team-b/job2", token);
        assertEquals(403, statusDenied.getStatusCode());
        assertEquals("FORBIDDEN", json(statusDenied).getString("status"));
        WebResponse pullDenied = get(anon, r, "script-sync-api/pull?job=team-b/job2", token);
        assertEquals(403, pullDenied.getStatusCode());
        assertEquals("FORBIDDEN", json(pullDenied).getString("status"));

        WebResponse reportDenied = postJson(anon, r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "team-b/job2").element("script", UPDATED).toString(),
                token);
        assertEquals(403, reportDenied.getStatusCode());
        assertEquals("FORBIDDEN", json(reportDenied).getString("status"));
        assertEquals(0, PluginImpl.get().pendingCount());

        WebResponse statusAllowed = get(anon, r, "script-sync-api/status?job=team-a/job1", token);
        assertEquals(200, statusAllowed.getStatusCode());
        assertEquals(INITIAL, json(get(anon, r, "script-sync-api/pull?job=team-a/job1", token)).getString("script"));
        WebResponse reportAllowed = postJson(anon, r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "team-a/job1").element("script", UPDATED)
                        .element("localPath", "team-a/job1.groovy").toString(), token);
        assertEquals(200, reportAllowed.getStatusCode());
        assertEquals("REPORTED", json(reportAllowed).getString("status"));

        // Admin updates the device scope through the nested API endpoint.
        JenkinsRule.WebClient admin = adminClient();
        WebResponse update = postJson(admin, r, "script-sync-api/device/scope",
                new JSONObject().element("deviceId", device.getId())
                        .element("scopes", net.sf.json.JSONArray.fromObject(java.util.Arrays.asList("team-b/*")))
                        .toString(), null);
        assertEquals(200, update.getStatusCode());
        JSONObject updateBody = json(update);
        assertEquals("UPDATED", updateBody.getString("status"));
        assertEquals("team-b/*", updateBody.getString("scopes"));
        assertEquals(java.util.Arrays.asList("team-b/*"), PluginImpl.get().findDevice(device.getId()).getScopes());

        WebResponse jobsAfter = get(anon, r, "script-sync-api/jobs", token);
        assertEquals(200, jobsAfter.getStatusCode());
        JSONObject jobsAfterBody = json(jobsAfter);
        assertEquals(1, jobsAfterBody.getJSONArray("jobs").size());
        assertEquals("team-b/job2", jobsAfterBody.getJSONArray("jobs").getJSONObject(0).getString("name"));
        WebResponse oldScopeDenied = get(anon, r, "script-sync-api/pull?job=team-a/job1", token);
        assertEquals(403, oldScopeDenied.getStatusCode());

        // Legacy /deviceScope path works and invalid patterns return 400.
        WebResponse legacy = postJson(admin, r, "script-sync-api/deviceScope",
                new JSONObject().element("deviceId", device.getId()).element("scope", "team-a/*, team-b/*")
                        .toString(), null);
        assertEquals(200, legacy.getStatusCode());
        assertEquals("team-a/*, team-b/*", json(legacy).getString("scopes"));
        WebResponse invalid = postJson(admin, r, "script-sync-api/device/scope",
                new JSONObject().element("deviceId", device.getId()).element("scope", "bad\\pattern").toString(),
                null);
        assertEquals(400, invalid.getStatusCode());
        assertEquals("BAD_REQUEST", json(invalid).getString("status"));
        WebResponse badCreate = postJson(admin, r, "script-sync-api/device/scope",
                new JSONObject().element("deviceId", "missing").element("scope", "team-a").toString(), null);
        assertEquals(404, badCreate.getStatusCode());
        assertEquals("DEVICE_NOT_FOUND", json(badCreate).getString("status"));
    }

    @Test
    public void invalidEnrollmentScopeIsRejected() {
        JSONObject result = SyncAuthService.createEnrollmentCode("admin", "bad\\scope");
        assertEquals("BAD_REQUEST", result.getString("status"));
        JSONObject ok = SyncAuthService.createEnrollmentCode("admin", "team-a/*; shared/job");
        assertEquals("OK", ok.getString("status"));
        assertEquals("team-a/*, shared/job", ok.getString("scopes"));
    }

    @Test
    public void dashboardShowsScopeFormAndEditsDeviceScope() throws Exception {
        MockFolder teamA = r.createFolder("team-a");
        createJob(teamA, "job1");
        JenkinsRule.WebClient admin = adminClient();
        HtmlPage dashboard = admin.goTo("manage/script-sync/");
        HtmlForm generate = dashboard.getFormByName("generateCode");
        assertNotNull(generate.getInputByName("scope"));
        ((HtmlInput) generate.getInputByName("scope")).setValueAttribute("team-a/*");
        org.htmlunit.html.HtmlButton generateButton = generate.getFirstByXPath(".//button[@type='submit']");
        HtmlPage codePage = generateButton.click();
        assertEquals(200, codePage.getWebResponse().getStatusCode());
        assertTrue(codePage.getWebResponse().getContentAsString().contains("team-a/*"));

        HtmlElement codeElement = codePage.getFirstByXPath("//code[contains(@class, 'script-sync-code')]");
        assertNotNull(codeElement);
        String code = codeElement.getTextContent().trim();
        JSONObject enrolled = SyncAuthService.enroll(code, "SCOPED-DEV", "127.0.0.1");
        assertEquals("ENROLLED", enrolled.getString("status"));
        assertEquals("team-a/*", enrolled.getString("scopes"));

        HtmlPage withDevice = admin.goTo("manage/script-sync/");
        assertNotNull(withDevice.getFirstByXPath("//td//span[contains(@class,'script-sync-device-scope')]"));
        assertTrue(withDevice.getWebResponse().getContentAsString().contains("team-a/*"));
        String deviceId = PluginImpl.get().listDevices().get(0).getId();
        HtmlForm scopeForm = withDevice.getFormByName("scope-" + deviceId);
        assertNotNull(scopeForm);
        ((HtmlInput) scopeForm.getInputByName("scopes")).setValueAttribute("team-a/*, shared/job");
        org.htmlunit.html.HtmlButton scopeButton = scopeForm.getFirstByXPath(".//button[@type='submit']");
        HtmlPage after = scopeButton.click();
        assertEquals(200, after.getWebResponse().getStatusCode());
        assertNotNull(after.getFirstByXPath("//div[contains(@class,'script-sync-alert-ok')]"));
        assertEquals(java.util.Arrays.asList("team-a/*", "shared/job"),
                PluginImpl.get().findDevice(deviceId).getScopes());
    }

    @Test
    public void nonAdminUserIsAuthorizedPerItemPermissions() throws Exception {
        WorkflowJob jobA = r.createProject(WorkflowJob.class, "job-a");
        jobA.setDefinition(new CpsFlowDefinition(INITIAL, true));
        jobA.save();
        WorkflowJob jobB = r.createProject(WorkflowJob.class, "job-b");
        jobB.setDefinition(new CpsFlowDefinition(INITIAL, true));
        jobB.save();

        r.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ).everywhere().to("alice")
                .grant(Item.READ, Item.CONFIGURE).onItems(jobA).to("alice"));

        JenkinsRule.WebClient alice = client();
        alice.login("alice");
        JenkinsRule.WebClient admin = adminClient();

        WebResponse jobs = get(alice, r, "script-sync-api/jobs", null);
        assertEquals(200, jobs.getStatusCode());
        assertEquals(1, json(jobs).getJSONArray("jobs").size());
        assertEquals("job-a", json(jobs).getJSONArray("jobs").getJSONObject(0).getString("name"));

        assertEquals(200, get(alice, r, "script-sync-api/status?job=job-a", null).getStatusCode());
        WebResponse deniedStatus = get(alice, r, "script-sync-api/status?job=job-b", null);
        assertEquals(403, deniedStatus.getStatusCode());
        assertEquals("FORBIDDEN", json(deniedStatus).getString("status"));
        assertEquals(200, get(alice, r, "script-sync-api/pull?job=job-a", null).getStatusCode());
        assertEquals(403, get(alice, r, "script-sync-api/pull?job=job-b", null).getStatusCode());

        WebResponse reportDenied = postJson(alice, r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "job-b").element("script", UPDATED).toString(), null);
        assertEquals(403, reportDenied.getStatusCode());
        assertEquals("FORBIDDEN", json(reportDenied).getString("status"));

        WebResponse report = postJson(alice, r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "job-a").element("script", UPDATED)
                        .element("localPath", "job-a.groovy").toString(), null);
        assertEquals(200, report.getStatusCode());
        JSONObject reported = json(report);
        assertEquals("REPORTED", reported.getString("status"));
        String changeId = reported.getString("id");
        assertEquals("alice", PluginImpl.get().get(changeId).getReportedBy());

        WebResponse validateAllowed = postJson(alice, r, "script-sync-api/validate",
                new JSONObject().element("jobFullName", "job-a").element("script", INITIAL).toString(), null);
        assertEquals(200, validateAllowed.getStatusCode());
        assertTrue(json(validateAllowed).getBoolean("valid"));
        WebResponse validateDenied = postJson(alice, r, "script-sync-api/validate",
                new JSONObject().element("jobFullName", "job-b").element("script", INITIAL).toString(), null);
        assertEquals(403, validateDenied.getStatusCode());
        WebResponse validateNoJob = postJson(alice, r, "script-sync-api/validate",
                new JSONObject().element("script", INITIAL).toString(), null);
        assertEquals(403, validateNoJob.getStatusCode());

        WebResponse adminOnly = get(alice, r, "script-sync-api/drift", null);
        assertEquals(403, adminOnly.getStatusCode());
        assertEquals("FORBIDDEN", json(adminOnly).getString("status"));
        WebResponse dismiss = postJson(alice, r, "script-sync-api/dismiss",
                new JSONObject().element("id", changeId).toString(), null);
        assertEquals(403, dismiss.getStatusCode());

        // Admin creates a change on job-b; alice can neither push nor dismiss it.
        WebResponse adminReport = postJson(admin, r, "script-sync-api/report",
                new JSONObject().element("jobFullName", "job-b").element("script", UPDATED).toString(), null);
        assertEquals(200, adminReport.getStatusCode());
        String otherId = json(adminReport).getString("id");
        WebResponse pushOther = postJson(alice, r, "script-sync-api/push",
                new JSONObject().element("id", otherId).toString(), null);
        assertEquals(403, pushOther.getStatusCode());
        assertEquals("FORBIDDEN", json(pushOther).getString("status"));

        WebResponse pushOwn = postJson(alice, r, "script-sync-api/push",
                new JSONObject().element("id", changeId).toString(), null);
        assertEquals(200, pushOwn.getStatusCode());
        assertEquals("APPLIED", json(pushOwn).getString("status"));
        assertEquals(UPDATED, SyncService.currentScript(jobA));
        assertFalse(PluginImpl.get().get(changeId).getStatus() == ChangeStatus.PENDING);
    }
}

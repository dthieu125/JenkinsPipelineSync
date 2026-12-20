package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import java.io.File;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import net.sf.json.JSONObject;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.htmlunit.html.HtmlElement;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

/**
 * Browser tests for the device enrollment setup UI on the Script Sync dashboard.
 */
public class SyncDashboardSetupUiTest {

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

    private JenkinsRule.WebClient adminClient() throws Exception {
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.login("admin");
        return wc;
    }

    private WorkflowJob createJob(String name) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(INITIAL, true));
        job.save();
        return job;
    }

    @Test
    public void dashboardShowsEnrollmentSectionAndDeviceTable() throws Exception {
        HtmlPage page = adminClient().goTo("manage/script-sync/");
        assertNotNull(page.getFirstByXPath("//h2[normalize-space(.)='Device enrollment']"));
        assertNotNull(page.getFormByName("generateCode"));
        assertNotNull(page.getFormByName("prune"));
        assertNotNull(page.getFirstByXPath("//pre[contains(@class, 'script-sync-command')]"));
        assertNotNull(page.getFirstByXPath("//*[contains(., 'No devices enrolled yet')]"));
        // Existing review table and filters are still rendered.
        assertNotNull(page.getFirstByXPath("//a[contains(@href, '?status=PENDING')]"));
    }

    @Test
    public void generateCodeRendersCodeOnce() throws Exception {
        JenkinsRule.WebClient admin = adminClient();
        HtmlPage dashboard = admin.goTo("manage/script-sync/");
        HtmlForm form = dashboard.getFormByName("generateCode");
        assertNotNull(form);
        HtmlElement submitButton = form.getFirstByXPath(".//button[@type='submit']");
        HtmlPage codePage = submitButton.click();
        assertEquals(200, codePage.getWebResponse().getStatusCode());

        HtmlElement codeElement = codePage.getFirstByXPath("//code[contains(@class, 'script-sync-code')]");
        assertNotNull("code block must be rendered", codeElement);
        String shown = codeElement.getTextContent().trim();
        assertTrue(shown, shown.matches("[0-9A-HJKMNP-TV-Z]{4}(-[0-9A-HJKMNP-TV-Z]{4}){7}"));
        assertNotNull(codePage.getFirstByXPath("//pre[contains(@class, 'script-sync-command')]"));
        assertNotNull(codePage.getFirstByXPath("//a[contains(@href, '/manage/script-sync/')]"));
        String cacheControl = codePage.getWebResponse().getResponseHeaderValue("Cache-Control");
        assertNotNull(cacheControl);
        assertTrue(cacheControl.contains("no-store"));

        String canonical = shown.replace("-", "");
        EnrollmentCode stored = PluginImpl.get().getEnrollmentCode();
        assertNotNull(stored);
        assertEquals(SyncAuthService.sha256Hex(canonical), stored.getCodeHash());
        assertEquals("admin", stored.getCreatedBy());

        File xmlFile = new File(r.jenkins.getRootDir(), "pipeline-script-sync.xml");
        assertTrue(xmlFile.isFile());
        String xml = new String(Files.readAllBytes(xmlFile.toPath()), StandardCharsets.UTF_8);
        assertTrue(xml.contains(SyncAuthService.sha256Hex(canonical)));
        assertFalse(xml.contains(canonical));
        assertFalse(xml.contains(shown));
    }

    @Test
    public void generatedCodeCanEnrollDevice() throws Exception {
        JenkinsRule.WebClient admin = adminClient();
        HtmlPage dashboard = admin.goTo("manage/script-sync/");
        HtmlForm form = dashboard.getFormByName("generateCode");
        HtmlElement submitButton = form.getFirstByXPath(".//button[@type='submit']");
        HtmlPage codePage = submitButton.click();
        HtmlElement codeElement = codePage.getFirstByXPath("//code[contains(@class, 'script-sync-code')]");
        String shown = codeElement.getTextContent().trim();

        JenkinsRule.WebClient anon = r.createWebClient();
        anon.setThrowExceptionOnFailingStatusCode(false);
        WebRequest request = new WebRequest(new URL(r.getURL(), "script-sync-api/enroll"), HttpMethod.POST);
        request.setAdditionalHeader("Content-Type", "application/json");
        request.setRequestBody(new JSONObject().element("code", shown)
                .element("deviceName", "WORKSTATION-01").toString());
        WebResponse response = anon.getPage(request).getWebResponse();
        assertEquals(200, response.getStatusCode());
        assertEquals("ENROLLED", JSONObject.fromObject(response.getContentAsString()).getString("status"));

        HtmlPage refreshed = admin.goTo("manage/script-sync/");
        assertNotNull("device row shows active status", refreshed.getFirstByXPath("//span[normalize-space(.)='ACTIVE']"));
        assertNotNull("device row shows device name", refreshed.getFirstByXPath("//td[contains(., 'WORKSTATION-01')]"));
        assertNotNull("active device has a revoke form", refreshed.getFirstByXPath("//form[starts-with(@name, 'revoke-')]"));
        assertNull(refreshed.getFirstByXPath("//*[contains(., 'No devices enrolled yet')]"));
    }

    @Test
    public void revokeButtonRevokesDevice() throws Exception {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JSONObject enrolled = SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1");
        String deviceId = enrolled.getString("deviceId");
        String token = enrolled.getString("token");

        JenkinsRule.WebClient admin = adminClient();
        HtmlPage dashboard = admin.goTo("manage/script-sync/");
        HtmlForm revokeForm = dashboard.getFormByName("revoke-" + deviceId);
        assertNotNull(revokeForm);
        HtmlElement button = revokeForm.getFirstByXPath(".//button[@type='submit']");
        assertNotNull(button);
        HtmlPage after = button.click();
        assertEquals(200, after.getWebResponse().getStatusCode());

        SyncDevice device = PluginImpl.get().findDevice(deviceId);
        assertTrue(device.isRevoked());
        assertEquals("admin", device.getRevokedBy());
        assertTrue(device.getRevokedAt() > 0);

        // Redirected back to the dashboard with the success alert; no revoke form remains.
        assertNotNull(after.getFirstByXPath("//*[contains(@class, 'script-sync-alert-ok')]"));
        assertNull("revoke form must be gone",
                after.getFirstByXPath("//form[@name='revoke-" + deviceId + "']"));
        assertNotNull(after.getFirstByXPath("//span[normalize-space(.)='REVOKED']"));

        // The revoked token is rejected on the next API call.
        JenkinsRule.WebClient anon = r.createWebClient();
        anon.setThrowExceptionOnFailingStatusCode(false);
        WebRequest request = new WebRequest(new URL(r.getURL(), "script-sync-api/jobs"), HttpMethod.GET);
        request.setAdditionalHeader("X-Script-Sync-Token", token);
        WebResponse response = anon.getPage(request).getWebResponse();
        assertEquals(401, response.getStatusCode());
        assertEquals("UNAUTHORIZED", JSONObject.fromObject(response.getContentAsString()).getString("status"));
    }

    @Test
    public void existingDashboardBehaviorStillWorks() throws Exception {
        createJob("demo-ui");
        JSONObject report = SyncService.report("demo-ui", UPDATED, "C:/local/demo-ui.groovy", null, "tester");
        String id = report.getString("id");

        JenkinsRule.WebClient wc = adminClient();
        HtmlPage pending = wc.goTo("manage/script-sync/?status=PENDING");
        assertNotNull(pending.getFirstByXPath("//a[contains(@href, '/manage/script-sync/change/" + id + "/')]"));
        assertNotNull(pending.getFormByName("prune"));
        assertNotNull(pending.getFirstByXPath("//a[contains(@href, '?status=ALL')]"));

        HtmlPage detail = wc.goTo("manage/script-sync/change/" + id + "/");
        assertNotNull(detail.getFirstByXPath("//tr[contains(@class, 'diff-change')]"));
        HtmlForm pushForm = detail.getFormByName("push");
        assertNotNull(pushForm);
        HtmlElement pushButton = pushForm.getFirstByXPath(".//button[@type='submit']");
        HtmlPage afterPush = pushButton.click();
        assertEquals("APPLIED", PluginImpl.get().get(id).getStatus().name());
        assertNotNull(afterPush);
        assertNull("action buttons hidden for terminal changes",
                wc.goTo("manage/script-sync/change/" + id + "/").getFirstByXPath("//form[@name='push']"));

        HtmlPage dashboardPage = wc.goTo("manage/script-sync/");
        HtmlForm pruneForm = dashboardPage.getFormByName("prune");
        HtmlElement pruneButton = pruneForm.getFirstByXPath(".//button[@type='submit']");
        HtmlPage afterPrune = pruneButton.click();
        assertNotNull(afterPrune);
    }
}

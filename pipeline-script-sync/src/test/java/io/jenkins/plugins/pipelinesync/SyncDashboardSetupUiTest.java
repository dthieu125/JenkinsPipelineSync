package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import hudson.security.csrf.DefaultCrumbIssuer;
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
import jenkins.model.Jenkins;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;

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

    private JenkinsRule.WebClient userClient(String user) throws Exception {
        JenkinsRule.WebClient wc = r.createWebClient();
        wc.setThrowExceptionOnFailingStatusCode(false);
        wc.login(user);
        return wc;
    }

    /**
     * admin gets Overall/ADMINISTER; alice gets only Overall/READ. A non-admin
     * POST therefore passes authentication, crumb and dispatch layers and is
     * decided by the handler's {@code checkAdminPermission()}.
     */
    private void useMockStrategyWithNonAdminRead() {
        r.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER).everywhere().to("admin")
                .grant(Jenkins.READ).everywhere().to("alice"));
    }

    /** Fetches a session-bound crumb as the given client and attaches it as a header. */
    private void addCrumb(JenkinsRule.WebClient wc, WebRequest request) throws Exception {
        WebResponse crumbResponse = wc.getPage(webRequest("crumbIssuer/api/json", HttpMethod.GET))
                .getWebResponse();
        assertEquals(200, crumbResponse.getStatusCode());
        JSONObject crumbJson = JSONObject.fromObject(crumbResponse.getContentAsString());
        request.setAdditionalHeader(crumbJson.getString("crumbRequestField"), crumbJson.getString("crumb"));
    }

    private WebRequest webRequest(String path, HttpMethod method) throws Exception {
        return new WebRequest(new URL(r.getURL(), path), method);
    }

    private static String normalizedText(HtmlPage page) {
        String text = page.getBody() == null ? null : page.getBody().getTextContent();
        return (text == null ? "" : text).replaceAll("\\s+", " ");
    }

    private WorkflowJob createJob(String name) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(INITIAL, true));
        job.save();
        return job;
    }

    @Test
    public void configurationEditorUsesPreviewBeforeWrite() throws Exception {
        createJob("ui-copy-source");
        JenkinsRule.WebClient wc = adminClient();
        wc.setConfirmHandler((page, message) -> true);
        HtmlPage page = wc.goTo("manage/script-sync/");
        page.executeJavaScript("document.getElementById('pipeline-config').open=true;"
                + "document.getElementById('config-job').value='ui-copy-source';"
                + "document.getElementById('config-load').click()");
        wc.waitForBackgroundJavaScript(3000);
        assertTrue(page.getElementById("config-status").getTextContent(),
                page.getElementById("config-status").getTextContent().startsWith("Loaded"));
        page.executeJavaScript("document.getElementById('config-job').value='ui-copy-target';"
                + "document.getElementById('config-preview').click()");
        wc.waitForBackgroundJavaScript(3000);
        assertNull(SyncService.findJob("ui-copy-target"));
        assertTrue(page.getElementById("config-status").getTextContent(),
                page.getElementById("config-diff").getTextContent().contains("pipeline.yaml"));
        page.executeJavaScript("document.getElementById('config-apply').click()");
        wc.waitForBackgroundJavaScript(3000);
        assertEquals(page.getElementById("config-status").getTextContent(), INITIAL,
                SyncService.currentScript(SyncService.findJob("ui-copy-target")));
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
        long ttlMinutes = SyncAuthService.ENROLLMENT_TTL_MS / 60_000L;
        assertEquals(ttlMinutes, new SyncDashboard().getEnrollmentTtlMinutes());
        assertTrue(normalizedText(page).contains("Codes expire after " + ttlMinutes + " minutes"));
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
        HtmlElement commandElement = codePage.getFirstByXPath("//pre[contains(@class, 'script-sync-command')]");
        assertNotNull(commandElement);
        assertNotNull(codePage.getFirstByXPath("//a[contains(@href, '/manage/script-sync/')]"));
        // Expiry shown on the page must match the authoritative enrollment TTL.
        long ttlMinutes = SyncAuthService.ENROLLMENT_TTL_MS / 60_000L;
        assertTrue(normalizedText(codePage).contains("expires after " + ttlMinutes + " minutes"));
        // The setup command must be built from the single displayed Jenkins URL.
        HtmlElement jenkinsUrlElement = codePage.getFirstByXPath("//p[contains(., 'Jenkins URL:')]/code");
        assertNotNull(jenkinsUrlElement);
        String displayedUrl = jenkinsUrlElement.getTextContent().trim();
        assertEquals(SyncDashboard.buildSetupCommand(displayedUrl), commandElement.getTextContent().trim());
        String cacheControl = codePage.getWebResponse().getResponseHeaderValue("Cache-Control");
        assertNotNull(cacheControl);
        assertTrue(cacheControl.contains("no-store"));

        String canonical = shown.replace("-", "");
        EnrollmentCode stored = PluginImpl.get().getEnrollmentCode();
        assertNotNull(stored);
        assertEquals(SyncAuthService.sha256Hex(canonical), stored.getCodeHash());
        assertEquals("admin", stored.getCreatedBy());
        assertEquals(SyncAuthService.ENROLLMENT_TTL_MS, stored.getExpiresAt() - stored.getCreatedAt());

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
        assertNotNull("device row shows active status",
                refreshed.getFirstByXPath("//span[contains(@class, 'script-sync-status-active') and normalize-space(.)='ACTIVE']"));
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
        assertNotNull(after.getFirstByXPath("//span[contains(@class, 'script-sync-status-revoked') and normalize-space(.)='REVOKED']"));
        assertTrue(normalizedText(after).contains("by admin"));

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

        assertNotNull(pending.getElementById("pipeline-config"));
        assertNotNull(pending.getFirstByXPath("//button[@id='config-apply' and @disabled]"));
        assertTrue(pending.asNormalizedText().contains("Pending (1)"));
        HtmlPage match = wc.goTo("manage/script-sync/?status=PENDING&job=DEMO");
        assertNotNull(match.getFirstByXPath("//a[contains(@href, '/job/demo-ui/')]"));
        HtmlPage other = wc.goTo("manage/script-sync/?status=PENDING&job=other");
        assertTrue(other.asNormalizedText().contains("No changes match"));

        HtmlElement review = match.getFirstByXPath("//a[contains(@href, '/change/" + id + "/')]");
        HtmlPage detail = review.click();
        assertNotNull(detail.getFirstByXPath("//a[contains(@href, '?status=PENDING&job=DEMO')]"));
        assertNotNull(detail.getFirstByXPath("//tr[contains(@class, 'diff-change')]"));
        HtmlForm pushForm = detail.getFormByName("push");
        assertNotNull(pushForm);
        HtmlElement pushButton = pushForm.getFirstByXPath(".//button[@type='submit']");
        assertEquals("Apply script to this job",pushButton.asNormalizedText());
        HtmlPage afterPush = pushButton.click();
        assertEquals("APPLIED", PluginImpl.get().get(id).getStatus().name());
        assertNotNull(afterPush);
        var revisited = wc.goTo("manage/script-sync/change/" + id + "/");
        HtmlElement unified = revisited.getFirstByXPath("//pre[@class='script-sync-unified']");
        assertNotNull(unified);
        assertTrue(unified.getTextContent().contains("v1"));
        assertTrue(unified.getTextContent().contains("v2"));
        assertNotNull("change detail shows the applied alert",
                afterPush.getFirstByXPath("//div[contains(@class, 'script-sync-alert-applied')]"));
        assertNotNull("change detail maps the STALE result",
                wc.goTo("manage/script-sync/change/" + id + "/?result=STALE&message=outdated")
                        .getFirstByXPath("//div[contains(@class, 'script-sync-alert-stale')]"));
        assertNotNull("change detail maps the DISMISSED result",
                wc.goTo("manage/script-sync/change/" + id + "/?result=DISMISSED&message=dropped")
                        .getFirstByXPath("//div[contains(@class, 'script-sync-alert-dismissed')]"));
        assertNull("action buttons hidden for terminal changes",
                wc.goTo("manage/script-sync/change/" + id + "/").getFirstByXPath("//form[@name='push']"));

        HtmlPage dashboardPage = wc.goTo("manage/script-sync/");
        HtmlForm pruneForm = dashboardPage.getFormByName("prune");
        HtmlElement pruneButton = pruneForm.getFirstByXPath(".//button[@type='submit']");
        HtmlPage afterPrune = pruneButton.click();
        assertNotNull(afterPrune);
    }

    @Test
    public void nonAdminCannotGenerateCode() throws Exception {
        r.jenkins.setCrumbIssuer(new DefaultCrumbIssuer(false));
        useMockStrategyWithNonAdminRead();
        JenkinsRule.WebClient alice = userClient("alice");
        WebRequest request = webRequest("manage/script-sync/generateCode", HttpMethod.POST);
        addCrumb(alice, request);
        WebResponse response = alice.getPage(request).getWebResponse();
        assertEquals(403, response.getStatusCode());
        String content = response.getContentAsString();
        // The 403 must come from the handler's Overall/Administer check, not the CrumbFilter.
        assertTrue(content, content.contains("Overall/Administer"));
        assertFalse(content.contains("No valid crumb"));
        assertNull("no enrollment code may be stored for a non-admin", PluginImpl.get().getEnrollmentCode());
    }

    @Test
    public void nonAdminCannotRevokeDevice() throws Exception {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JSONObject enrolled = SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1");
        assertEquals("ENROLLED", enrolled.getString("status"));
        String deviceId = enrolled.getString("deviceId");

        r.jenkins.setCrumbIssuer(new DefaultCrumbIssuer(false));
        useMockStrategyWithNonAdminRead();
        JenkinsRule.WebClient alice = userClient("alice");
        WebRequest request = webRequest("manage/script-sync/revokeDevice", HttpMethod.POST);
        addCrumb(alice, request);
        request.setAdditionalHeader("Content-Type", "application/x-www-form-urlencoded");
        request.setRequestBody("deviceId=" + deviceId);
        WebResponse response = alice.getPage(request).getWebResponse();
        assertEquals(403, response.getStatusCode());
        String content = response.getContentAsString();
        // The 403 must come from the handler's Overall/Administer check, not the CrumbFilter.
        assertTrue(content, content.contains("Overall/Administer"));
        assertFalse(content.contains("No valid crumb"));
        assertFalse("device must stay active after a non-admin revoke attempt",
                PluginImpl.get().findDevice(deviceId).isRevoked());
    }

    @Test
    public void adminGetGenerateCodeIsMethodNotAllowed() throws Exception {
        JenkinsRule.WebClient admin = adminClient();
        WebResponse response = admin.getPage(webRequest("manage/script-sync/generateCode", HttpMethod.GET))
                .getWebResponse();
        assertEquals(405, response.getStatusCode());
        assertNull("a GET must not create an enrollment code", PluginImpl.get().getEnrollmentCode());
    }

    @Test
    public void adminPostWithoutCrumbIsForbidden() throws Exception {
        JenkinsRule.WebClient admin = adminClient();
        r.jenkins.setCrumbIssuer(new DefaultCrumbIssuer(false));
        WebResponse response = admin.getPage(webRequest("manage/script-sync/generateCode", HttpMethod.POST))
                .getWebResponse();
        assertEquals(403, response.getStatusCode());
        assertNull("a crumb-less POST must not create an enrollment code",
                PluginImpl.get().getEnrollmentCode());
    }

    @Test
    public void maliciousDeviceNameIsEscapedAndConfirmIntact() throws Exception {
        String evilName = "x\"><script>alert(1)</script>";
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JSONObject enrolled = SyncAuthService.enroll(code, evilName, "127.0.0.1");
        assertEquals("ENROLLED", enrolled.getString("status"));
        String deviceId = enrolled.getString("deviceId");

        HtmlPage page = adminClient().goTo("manage/script-sync/");
        assertTrue("device name must render as literal text", normalizedText(page).contains(evilName));
        HtmlElement nameElement = page.getFirstByXPath("//td/strong");
        assertNotNull(nameElement);
        assertEquals(evilName, nameElement.getTextContent());
        assertNull("no injected script element",
                page.getFirstByXPath("//script[contains(., 'alert(1)')]"));
        assertNull("no injected event handler",
                page.getFirstByXPath("//*[contains(@onclick, 'alert(1)')]"));

        HtmlForm revokeForm = page.getFormByName("revoke-" + deviceId);
        assertNotNull(revokeForm);
        HtmlElement button = revokeForm.getFirstByXPath(".//button[@type='submit']");
        assertNotNull(button);
        assertEquals("Revoke device " + evilName
                        + "? The watcher on this device stops working immediately.",
                button.getAttribute("data-confirm"));
        assertEquals("return confirm(this.getAttribute('data-confirm'));",
                button.getAttribute("onclick"));
    }

    @Test
    public void cancellingRevokeConfirmationKeepsDeviceActive() throws Exception {
        String code = SyncAuthService.createEnrollmentCode("admin").getString("code");
        JSONObject enrolled = SyncAuthService.enroll(code, "WORKSTATION-01", "127.0.0.1");
        String deviceId = enrolled.getString("deviceId");

        JenkinsRule.WebClient wc = adminClient();
        String[] seenConfirm = new String[1];
        wc.setConfirmHandler((page, message) -> {
            seenConfirm[0] = message;
            return false;
        });
        HtmlPage dashboard = wc.goTo("manage/script-sync/");
        HtmlForm revokeForm = dashboard.getFormByName("revoke-" + deviceId);
        assertNotNull(revokeForm);
        HtmlElement button = revokeForm.getFirstByXPath(".//button[@type='submit']");
        assertNotNull(button);
        button.click();

        assertEquals("Revoke device WORKSTATION-01? The watcher on this device stops working immediately.",
                seenConfirm[0]);
        assertFalse("a cancelled confirmation must not revoke the device",
                PluginImpl.get().findDevice(deviceId).isRevoked());

        HtmlPage refreshed = wc.goTo("manage/script-sync/");
        assertNotNull(refreshed.getFirstByXPath(
                "//span[contains(@class, 'script-sync-status-active') and normalize-space(.)='ACTIVE']"));
        assertNotNull(refreshed.getFormByName("revoke-" + deviceId));
    }

    @Test
    public void arbitraryResultIsNotReflectedInAlertClass() throws Exception {
        HtmlPage page = adminClient().goTo(
                "manage/script-sync/?result=EVIL%22onclick%3D%22alert(1)&message=hello");
        HtmlElement alert = page.getFirstByXPath("//div[contains(@class, 'script-sync-alert')]");
        assertNotNull(alert);
        assertEquals("script-sync-alert", alert.getAttribute("class").trim());
        assertNull(page.getFirstByXPath("//script[contains(., 'alert(1)')]"));
    }

    @Test
    public void setupCommandIsSafelyQuotedAndHandlesEmptyRoot() {
        String base = "powershell -ExecutionPolicy Bypass -File .\\watcher\\setup.ps1";
        assertEquals(base + " -JenkinsUrl 'https://ci.example/jenkins'",
                SyncDashboard.buildSetupCommand("https://ci.example/jenkins/"));
        assertEquals(base + " -JenkinsUrl 'https://ci.example/a''b$c`d\"e\\f'",
                SyncDashboard.buildSetupCommand("https://ci.example/a'b$c`d\"e\\f/"));
        assertEquals(base, SyncDashboard.buildSetupCommand(""));
        assertEquals(base, SyncDashboard.buildSetupCommand(null));
        assertEquals(base, SyncDashboard.buildSetupCommand("///"));
        assertFalse(SyncDashboard.buildSetupCommand("").contains("-JenkinsUrl"));
    }

    @Test
    public void deviceDisplayNameAndRevokeGuardsHandleBlankValues() {
        SyncDashboard dashboard = new SyncDashboard();

        SyncDevice named = new SyncDevice();
        named.setId("12345678-aaaa");
        named.setName("  WORKSTATION-01  ");
        assertEquals("WORKSTATION-01", dashboard.displayName(named));

        SyncDevice blankName = new SyncDevice();
        blankName.setId("abcdef12-3456");
        blankName.setName("   ");
        assertEquals("abcdef12", dashboard.displayName(blankName));

        SyncDevice unnamed = new SyncDevice();
        unnamed.setId("fedcba98-3456");
        unnamed.setName(null);
        assertEquals("fedcba98", dashboard.displayName(unnamed));

        assertEquals("fallback-id", SyncDashboard.deviceDisplayName(new SyncDevice(), "fallback-id"));
        assertEquals("unknown device", SyncDashboard.deviceDisplayName(new SyncDevice(), null));
        assertEquals("unknown device", SyncDashboard.deviceDisplayName(null, " "));

        assertFalse(dashboard.hasRevokedAt(unnamed));
        assertFalse(dashboard.hasRevokedBy(unnamed));
        unnamed.setRevokedAt(123L);
        unnamed.setRevokedBy(" admin ");
        assertTrue(dashboard.hasRevokedAt(unnamed));
        assertTrue(dashboard.hasRevokedBy(unnamed));
        unnamed.setRevokedBy("  ");
        assertFalse(dashboard.hasRevokedBy(unnamed));
    }
}

package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.*;

import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import hudson.security.csrf.DefaultCrumbIssuer;
import net.sf.json.JSONObject;
import org.htmlunit.html.HtmlButton;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlInput;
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
        ((HtmlInput) form.getInputByName("historyMaxVersionsPerJob")).setValueAttribute("10");
        ((HtmlInput) form.getInputByName("historyMaxTotalChars")).setValueAttribute("1048576");
        ((HtmlInput) form.getInputByName("historyRetentionDays")).setValueAttribute("30");
        HtmlButton button = form.getFirstByXPath(".//button[@type='submit']");
        HtmlPage after = button.click();
        assertEquals(200, after.getWebResponse().getStatusCode());
        assertNotNull(after.getFirstByXPath("//div[contains(@class,'script-sync-alert')]"));
        assertEquals(10, PluginImpl.get().getHistoryMaxVersionsPerJob());
        assertEquals(30, PluginImpl.get().getHistoryRetentionDays());
    }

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
        org.htmlunit.html.HtmlButton confirmButton = rollback.getFirstByXPath(".//button[@type='submit']");
        assertTrue(confirmButton.getAttribute("onclick").contains("confirm("));
        org.htmlunit.html.HtmlForm targetForm = page.getFirstByXPath(
                "//form[contains(@name,'rollback-" + baselineId + "')]");
        assertNotNull(targetForm);
        HtmlButton submit = targetForm.getFirstByXPath(".//button[@type='submit']");
        HtmlPage after = submit.click();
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
        HtmlButton submit = push.getFirstByXPath(".//button[@type='submit']");
        HtmlPage after = submit.click();
        assertEquals(200, after.getWebResponse().getStatusCode());
        assertNotNull(after.getFirstByXPath("//div[contains(@class,'script-sync-alert-error')]"));
        assertTrue(after.getWebResponse().getContentAsString().contains("VALIDATION_FAILED"));
        assertEquals(ChangeStatus.PENDING, PluginImpl.get().get(id).getStatus());
        assertEquals(V1, SyncService.currentScript(SyncService.findJob("ui-invalid")));

        HtmlPage detailAgain = admin.goTo("manage/script-sync/change/" + id + "/");
        HtmlForm forced = detailAgain.getFormByName("push");
        ((org.htmlunit.html.HtmlCheckBoxInput) forced.getInputByName("skipValidation")).setChecked(true);
        HtmlButton forceSubmit = forced.getFirstByXPath(".//button[@type='submit']");
        HtmlPage applied = forceSubmit.click();
        assertEquals(200, applied.getWebResponse().getStatusCode());
        assertEquals(ChangeStatus.APPLIED, PluginImpl.get().get(id).getStatus());
        assertEquals(invalid, SyncService.currentScript(SyncService.findJob("ui-invalid")));
    }
}

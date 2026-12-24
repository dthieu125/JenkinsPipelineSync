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
}

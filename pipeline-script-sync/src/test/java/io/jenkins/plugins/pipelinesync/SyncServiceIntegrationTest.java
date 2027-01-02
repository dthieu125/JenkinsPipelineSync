package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import net.sf.json.JSONObject;
import org.htmlunit.html.HtmlElement;
import org.htmlunit.html.HtmlForm;
import org.htmlunit.html.HtmlPage;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

/**
 * End-to-end flow tests against an embedded Jenkins.
 */
public class SyncServiceIntegrationTest {

    @Rule
    public JenkinsRule r = new JenkinsRule();

    private static final String INITIAL = "pipeline {\n  agent any\n  stages {\n    stage('b') {\n      steps {\n        echo 'v1'\n      }\n    }\n  }\n}\n";
    private static final String UPDATED = "pipeline {\n  agent any\n  stages {\n    stage('b') {\n      steps {\n        echo 'v2'\n      }\n    }\n  }\n}\n";

    private WorkflowJob createJob(String name) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(INITIAL, true));
        job.save();
        return job;
    }

    @Test
    public void reportThenPushAppliesScript() throws Exception {
        WorkflowJob job = createJob("demo");

        JSONObject report = SyncService.report("demo", UPDATED, "C:/local/demo.groovy", "note", "tester");
        assertEquals("REPORTED", report.getString("status"));
        String id = report.getString("id");
        assertNotNull(id);

        JSONObject pushed = SyncService.push(id);
        assertEquals("APPLIED", pushed.getString("status"));
        assertEquals(UPDATED, SyncService.currentScript(job));
        assertEquals("APPLIED", PluginImpl.get().get(id).getStatus().name());
        var detail = new SyncDashboard.ChangeDetail(PluginImpl.get().get(id));
        assertTrue(detail.isDiffAvailable());
        assertTrue(detail.getUnified().contains("-        echo 'v1'"));
        assertTrue(detail.getUnified().contains("+        echo 'v2'"));
        assertFalse(detail.getSideBySide().isEmpty());
        assertNull(PluginImpl.get().get(id).getOldScript());
        assertNull(PluginImpl.get().get(id).getProposedScript());
    }

    @Test
    public void pushDetectsStaleWhenJenkinsChanged() throws Exception {
        createJob("demo2");

        JSONObject report = SyncService.report("demo2", UPDATED, "C:/local/demo2.groovy", null, "tester");
        assertEquals("REPORTED", report.getString("status"));

        // Someone edits the script on the Jenkins side after the report.
        WorkflowJob job = SyncService.findJob("demo2");
        job.setDefinition(new CpsFlowDefinition("pipeline {\n  agent none\n}\n", true));
        job.save();

        JSONObject pushed = SyncService.push(report.getString("id"));
        assertEquals("STALE", pushed.getString("status"));
        assertEquals("STALE", PluginImpl.get().get(report.getString("id")).getStatus().name());
    }

    @Test
    public void identicalReportReturnsUnchanged() throws Exception {
        createJob("demo3");

        JSONObject res = SyncService.report("demo3", INITIAL, null, null, "tester");
        assertEquals("UNCHANGED", res.getString("status"));
    }

    @Test
    public void directPushReconcilesPendingEntries() throws Exception {
        createJob("demo4");

        JSONObject report = SyncService.report("demo4", UPDATED, "C:/local/demo4.groovy", null, "tester");
        assertEquals("REPORTED", report.getString("status"));

        // The watcher pushes the very same content directly.
        JSONObject direct = SyncService.pushScript("demo4", UPDATED);
        assertEquals("APPLIED", direct.getString("status"));

        PendingChange change = PluginImpl.get().get(report.getString("id"));
        assertEquals(ChangeStatus.APPLIED, change.getStatus());
    }

    @Test
    public void nonActionableChangesRejectPushAndDismiss() throws Exception {
        createJob("demo5");
        JSONObject report = SyncService.report("demo5", UPDATED, "demo5.groovy", null, "tester");
        String id = report.getString("id");

        assertEquals("APPLIED", SyncService.push(id).getString("status"));
        assertEquals("NOT_ACTIONABLE", SyncService.push(id).getString("status"));
        assertEquals("NOT_ACTIONABLE", SyncService.dismiss(id).getString("status"));

        JSONObject dismissedReport = SyncService.report("demo5", UPDATED.replace("v2", "v3"),
                "demo5.groovy", null, "tester");
        String dismissedId = dismissedReport.getString("id");
        assertEquals("DISMISSED", SyncService.dismiss(dismissedId).getString("status"));
        assertEquals("NOT_ACTIONABLE", SyncService.dismiss(dismissedId).getString("status"));
        assertEquals("NOT_ACTIONABLE", SyncService.push(dismissedId).getString("status"));
    }

    @Test
    public void reportAndDirectPushShareValidation() throws Exception {
        createJob("demo6");
        assertEquals("ERROR", SyncService.report("demo6", "", null, null, "tester").getString("status"));
        assertEquals("ERROR", SyncService.pushScript("demo6", "").getString("status"));
        assertEquals("ERROR", SyncService.report("demo6", "   \n", null, null, "tester").getString("status"));
        String tooLarge = new String(new char[SyncService.MAX_SCRIPT_LENGTH + 1]).replace('\0', 'x');
        assertEquals("TOO_LARGE", SyncService.report("demo6", tooLarge, null, null, "tester").getString("status"));
        assertEquals("TOO_LARGE", SyncService.pushScript("demo6", tooLarge).getString("status"));
        String longName = new String(new char[SyncService.MAX_JOB_NAME_LENGTH + 1]).replace('\0', 'a');
        assertEquals("ERROR", SyncService.report(longName, "script", null, null, "tester").getString("status"));
        assertEquals("ERROR", SyncService.pushScript(longName, "script").getString("status"));
    }

    @Test
    public void refreshRejectsScriptThatExceedsTotalStorageCap() throws Exception {
        createJob("demo-refresh-limit");
        JSONObject first = SyncService.report("demo-refresh-limit", UPDATED,
                "demo-refresh-limit.groovy", null, "tester");
        assertEquals("REPORTED", first.getString("status"));
        String id = first.getString("id");
        PendingChange change = PluginImpl.get().get(id);
        long reportedAt = change.getReportedAt();
        assertEquals(INITIAL, change.getOldScript());
        assertEquals(UPDATED, change.getProposedScript());

        // Test seam: make the cap just smaller than a full refresh would need,
        // without allocating tens of megabytes of script text.
        long originalLimit = SyncService.totalScriptLimit;
        try {
            // A refresh replaces both snapshots with the same combined size
            // as the existing entry, so the net delta equals that size.
            SyncService.totalScriptLimit = PluginImpl.get().totalScriptChars() - 1;
            JSONObject tooLarge = SyncService.report("demo-refresh-limit", UPDATED,
                    "demo-refresh-limit.groovy", null, "tester");
            assertEquals("TOO_LARGE", tooLarge.getString("status"));
        } finally {
            SyncService.totalScriptLimit = originalLimit;
        }

        // The rejected refresh must not mutate the existing pending change.
        PendingChange unchanged = PluginImpl.get().get(id);
        assertEquals(INITIAL, unchanged.getOldScript());
        assertEquals(UPDATED, unchanged.getProposedScript());
        assertEquals(ChangeStatus.PENDING, unchanged.getStatus());
        assertEquals(reportedAt, unchanged.getReportedAt());

        // A refresh within the real cap still works after the limit is restored.
        JSONObject refreshed = SyncService.report("demo-refresh-limit", UPDATED,
                "demo-refresh-limit.groovy", null, "tester");
        assertEquals("REPORTED", refreshed.getString("status"));
        assertEquals(id, refreshed.getString("id"));
        assertEquals(false, refreshed.getBoolean("created"));
    }

    @Test
    public void reReportRefreshesTimestampAndFlagsRebase() throws Exception {
        createJob("demo7");
        JSONObject first = SyncService.report("demo7", UPDATED, "demo7.groovy", null, "tester");
        String id = first.getString("id");
        PendingChange change = PluginImpl.get().get(id);
        long originalReportedAt = change.getReportedAt();
        change.setStatus(ChangeStatus.STALE);

        JSONObject second = SyncService.report("demo7", UPDATED, "demo7.groovy", null, "tester");
        assertEquals(id, second.getString("id"));
        assertEquals("REPORTED", second.getString("status"));
        assertEquals(false, second.getBoolean("created"));
        assertEquals(true, second.getBoolean("rebased"));
        assertEquals(PENDING(), PluginImpl.get().get(id).getStatus().name());
        assertEquals(true, PluginImpl.get().get(id).getReportedAt() >= originalReportedAt);
    }

    private static String PENDING() {
        return ChangeStatus.PENDING.name();
    }

    @Test
    public void pendingCountsOnlyActionableEntries() throws Exception {
        createJob("demo8");
        JSONObject report = SyncService.report("demo8", UPDATED, "demo8.groovy", null, "tester");
        assertEquals(1, SyncService.describeJob(SyncService.findJob("demo8")).getInt("pendingChanges"));
        assertEquals(1, PluginImpl.get().actionableCountForJob("demo8"));
        assertEquals(1, PluginImpl.get().listActionableForJob("demo8").size());

        SyncService.push(report.getString("id"));
        JSONObject status = SyncService.describeJob(SyncService.findJob("demo8"));
        assertEquals(0, status.getInt("pendingChanges"));
        assertEquals(0, status.getJSONArray("actionableChanges").size());
        assertEquals(0, PluginImpl.get().actionableCountForJob("demo8"));
        assertEquals(1, PluginImpl.get().listForJob("demo8").size());
    }

    @Test
    public void sha256HashMatchesWatcherConvention() throws Exception {
        String sample = "pipeline {\n  // tiếng Việt\n  echo 'Xin chào'\r\n}\r\n";
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(sample.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder();
        for (byte b : hash) {
            hex.append(String.format("%02x", b));
        }
        assertEquals(hex.toString(), SyncService.scriptHash(sample));
        assertEquals(64, SyncService.scriptHash(sample).length());
    }

    @Test
    public void webUiDashboardDetailAndActionsWork() throws Exception {
        createJob("demo9");
        JSONObject report = SyncService.report("demo9", UPDATED, "C:/local/demo9.groovy", null, "tester");
        String id = report.getString("id");

        JenkinsRule.WebClient wc = r.createWebClient();
        HtmlPage dashboard = wc.goTo("manage/script-sync/");
        assertNotNull(dashboard.getFirstByXPath("//a[contains(@href, '/manage/script-sync/change/" + id + "/')]"));

        HtmlPage detail = wc.goTo("manage/script-sync/change/" + id + "/");
        assertNotNull(detail.getFirstByXPath("//tr[contains(@class, 'diff-change')]"));
        assertNull("raw span markup must not be double-escaped as text",
                detail.getFirstByXPath("//td[contains(., '&lt;span')]"));

        HtmlForm pushForm = detail.getFormByName("push");
        HtmlElement pushButton = pushForm.getFirstByXPath(".//button[@type='submit']");
        HtmlPage afterPush = pushButton.click();
        assertEquals("APPLIED", PluginImpl.get().get(id).getStatus().name());
        assertNotNull(afterPush);

        HtmlPage after = wc.goTo("manage/script-sync/change/" + id + "/");
        assertNull("action buttons hidden for terminal changes", after.getFirstByXPath("//form[@name='push']"));
    }

    @Test
    public void webUiDismissActionWorks() throws Exception {
        createJob("demo10");
        JSONObject report = SyncService.report("demo10", UPDATED, "C:/local/demo10.groovy", null, "tester");
        String id = report.getString("id");

        JenkinsRule.WebClient wc = r.createWebClient();
        HtmlPage detail = wc.goTo("manage/script-sync/change/" + id + "/");
        HtmlForm dismissForm = detail.getFormByName("dismiss");
        HtmlElement dismissButton = dismissForm.getFirstByXPath(".//button[@type='submit']");
        HtmlPage afterDismiss = dismissButton.click();
        assertEquals("DISMISSED", PluginImpl.get().get(id).getStatus().name());
        assertNotNull(afterDismiss);
        assertNull("action buttons hidden after dismiss",
                wc.goTo("manage/script-sync/change/" + id + "/").getFirstByXPath("//form[@name='dismiss']"));
    }

    @Test
    public void webUiEscapesRawHtmlInDiffExactlyOnce() throws Exception {
        createJob("demo11");
        String unsafe = "pipeline {\n  agent any\n  stages {\n    stage('x') {\n      steps {\n"
                + "        echo '<script>alert(1)</script>'\n      }\n    }\n  }\n}\n";
        JSONObject report = SyncService.report("demo11", unsafe, "C:/local/demo11.groovy", null, "tester");
        String id = report.getString("id");

        JenkinsRule.WebClient wc = r.createWebClient();
        HtmlPage detail = wc.goTo("manage/script-sync/change/" + id + "/");
        assertNull("script tag must be escaped, not injected",
                detail.getFirstByXPath("//td//script[contains(., 'alert(1)')]"));
        assertNull("span markup must not be double-escaped as visible text",
                detail.getFirstByXPath("//td[contains(., '&lt;span')]"));
        assertNotNull("raw source text is visible as escaped content",
                detail.getFirstByXPath("//td[contains(., '<script>alert(1)</script>')]"));
    }
}

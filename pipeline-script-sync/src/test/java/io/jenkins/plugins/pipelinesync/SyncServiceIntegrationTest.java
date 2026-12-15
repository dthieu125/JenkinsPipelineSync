package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

import net.sf.json.JSONObject;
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

    @Test
    public void reportThenPushAppliesScript() throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, "demo");
        job.setDefinition(new CpsFlowDefinition(INITIAL, true));
        job.save();

        JSONObject report = SyncService.report("demo", UPDATED, "C:/local/demo.groovy", "note", "tester");
        assertEquals("REPORTED", report.getString("status"));
        String id = report.getString("id");
        assertNotNull(id);

        JSONObject pushed = SyncService.push(id);
        assertEquals("APPLIED", pushed.getString("status"));
        assertEquals(UPDATED, SyncService.currentScript(job));
    }

    @Test
    public void pushDetectsStaleWhenJenkinsChanged() throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, "demo2");
        job.setDefinition(new CpsFlowDefinition(INITIAL, true));
        job.save();

        JSONObject report = SyncService.report("demo2", UPDATED, "C:/local/demo2.groovy", null, "tester");
        assertEquals("REPORTED", report.getString("status"));

        // Someone edits the script on the Jenkins side after the report.
        job.setDefinition(new CpsFlowDefinition("pipeline {\n  agent none\n}\n", true));
        job.save();

        JSONObject pushed = SyncService.push(report.getString("id"));
        assertEquals("STALE", pushed.getString("status"));
        assertEquals("STALE", PluginImpl.get().get(report.getString("id")).getStatus().name());
    }

    @Test
    public void identicalReportReturnsUnchanged() throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, "demo3");
        job.setDefinition(new CpsFlowDefinition(INITIAL, true));
        job.save();

        JSONObject res = SyncService.report("demo3", INITIAL, null, null, "tester");
        assertEquals("UNCHANGED", res.getString("status"));
    }

    @Test
    public void directPushReconcilesPendingEntries() throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, "demo4");
        job.setDefinition(new CpsFlowDefinition(INITIAL, true));
        job.save();

        JSONObject report = SyncService.report("demo4", UPDATED, "C:/local/demo4.groovy", null, "tester");
        assertEquals("REPORTED", report.getString("status"));

        // The watcher pushes the very same content directly.
        JSONObject direct = SyncService.pushScript("demo4", UPDATED);
        assertEquals("APPLIED", direct.getString("status"));

        PendingChange change = PluginImpl.get().get(report.getString("id"));
        assertEquals(ChangeStatus.APPLIED, change.getStatus());
    }
}

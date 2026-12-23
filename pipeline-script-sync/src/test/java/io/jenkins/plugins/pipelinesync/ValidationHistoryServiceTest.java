package io.jenkins.plugins.pipelinesync;

import static org.junit.Assert.*;

import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.FullControlOnceLoggedInAuthorizationStrategy;
import java.io.IOException;
import java.util.List;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.jvnet.hudson.test.JenkinsRule;

public class ValidationHistoryServiceTest {
    @Rule
    public JenkinsRule r = new JenkinsRule();

    @Before
    public void setUpSecurity() {
        r.jenkins.setSecurityRealm(r.createDummySecurityRealm());
        FullControlOnceLoggedInAuthorizationStrategy strategy = new FullControlOnceLoggedInAuthorizationStrategy();
        strategy.setAllowAnonymousRead(false);
        r.jenkins.setAuthorizationStrategy(strategy);
    }

    private static final String INITIAL = "pipeline {\n  agent any\n  stages {\n    stage('a') {\n"
            + "      steps { echo 'v1' }\n    }\n  }\n}\n";
    private static final String UPDATED = INITIAL.replace("v1", "v2");
    private static final String INVALID = "node {\n  echo 'missing brace'\n";

    private WorkflowJob createJob(String name) throws Exception {
        WorkflowJob job = r.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition(INITIAL, true));
        job.save();
        return job;
    }

    @Test
    public void reportCapturesSystemBaselineOnlyAndNotProposedScript() throws Exception {
        createJob("job1");
        JSONObject report = SyncService.report("job1", UPDATED, "a.groovy", null, "device:pc");
        assertEquals("REPORTED", report.getString("status"));
        List<ScriptVersion> history = PluginImpl.get().listHistory("job1");
        assertEquals(1, history.size());
        assertEquals("baseline", history.get(0).getSource());
        assertEquals("system", history.get(0).getActor());
        assertEquals(INITIAL, history.get(0).getScript());
        assertEquals(1L, history.get(0).getRevision());
        // report idempotence still works and does not duplicate baseline
        SyncService.report("job1", UPDATED, "a.groovy", null, "device:pc");
        assertEquals(1, PluginImpl.get().listHistory("job1").size());
    }

    @Test
    public void invalidPushAndDirectPushDoNotWriteJobPendingOrHistory() throws Exception {
        WorkflowJob job = createJob("job2");
        JSONObject report = SyncService.report("job2", INVALID, "a.groovy", null, "admin");
        assertEquals("REPORTED", report.getString("status"));
        int pendingBefore = PluginImpl.get().listForJob("job2").size();
        int historyBefore = PluginImpl.get().listHistory("job2").size();

        JSONObject push = SyncService.push(report.getString("id"));
        assertEquals("VALIDATION_FAILED", push.getString("status"));
        assertTrue(push.has("errors"));
        assertEquals(INITIAL, SyncService.currentScript(job));
        assertEquals(ChangeStatus.PENDING, PluginImpl.get().get(report.getString("id")).getStatus());
        assertEquals(pendingBefore, PluginImpl.get().listForJob("job2").size());
        assertEquals(historyBefore, PluginImpl.get().listHistory("job2").size());

        JSONObject direct = SyncService.pushScript("job2", INVALID);
        assertEquals("VALIDATION_FAILED", direct.getString("status"));
        assertEquals(INITIAL, SyncService.currentScript(job));
        assertEquals(historyBefore, PluginImpl.get().listHistory("job2").size());
    }

    @Test
    public void skipValidationAppliesAndRecordsValidationSkipped() throws Exception {
        createJob("job3");
        JSONObject direct;
        try (ACLContext ignored = ACL.as2(User.getById("admin", true).impersonate2())) {
            direct = SyncService.pushScript("job3", INVALID, true);
        }
        assertEquals("APPLIED", direct.getString("status"));
        assertTrue(direct.getBoolean("validationSkipped"));
        assertEquals(INVALID, SyncService.currentScript(SyncService.findJob("job3")));
        List<ScriptVersion> history = PluginImpl.get().listHistory("job3");
        assertEquals(2, history.size());
        assertEquals("baseline", history.get(1).getSource());
        assertEquals("direct-push", history.get(0).getSource());
        assertEquals("admin", history.get(0).getActor());
        assertTrue(history.get(0).isValidationSkipped());
    }

    @Test
    public void validPushRecordsBaselineThenAppliedVersionAndReconcilesPending() throws Exception {
        createJob("job4");
        JSONObject report = SyncService.report("job4", UPDATED, "a.groovy", null, "admin");
        JSONObject push = SyncService.push(report.getString("id"));
        assertEquals("APPLIED", push.getString("status"));
        assertTrue(push.has("historyVersionId"));
        List<ScriptVersion> history = PluginImpl.get().listHistory("job4");
        assertEquals(2, history.size());
        assertEquals("push", history.get(0).getSource());
        assertEquals(UPDATED, history.get(0).getScript());
        assertEquals("baseline", history.get(1).getSource());
        assertEquals(ChangeStatus.APPLIED, PluginImpl.get().get(report.getString("id")).getStatus());
    }

    @Test
    public void noOpDirectPushAddsNoHistory() throws Exception {
        createJob("job5");
        JSONObject res = SyncService.pushScript("job5", INITIAL);
        assertEquals("UNCHANGED", res.getString("status"));
        assertTrue(PluginImpl.get().listHistory("job5").isEmpty());
    }

    @Test
    public void saveFailureRestoresStateAndJobScript() throws Exception {
        WorkflowJob job = createJob("job6");
        JSONObject report = SyncService.report("job6", UPDATED, "a.groovy", null, "admin");
        int historyBefore = PluginImpl.get().listHistory("job6").size();
        PluginImpl.get().failNextSaveForTests(new IOException("disk full"));
        JSONObject push = SyncService.push(report.getString("id"));
        assertEquals("ERROR", push.getString("status"));
        assertEquals(INITIAL, SyncService.currentScript(job));
        assertEquals(ChangeStatus.PENDING, PluginImpl.get().get(report.getString("id")).getStatus());
        assertEquals(historyBefore, PluginImpl.get().listHistory("job6").size());
    }
}

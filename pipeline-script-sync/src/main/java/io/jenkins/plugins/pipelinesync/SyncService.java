package io.jenkins.plugins.pipelinesync;

import hudson.Util;
import hudson.model.User;
import java.io.IOException;
import java.util.List;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.flow.FlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;

/**
 * Business logic shared by the REST API and the web UI. Every mutating entry
 * point verifies that the current user has Jenkins.ADMINISTER.
 */
public final class SyncService {

    private static final Logger LOGGER = Logger.getLogger(SyncService.class.getName());

    /** Refuse scripts larger than 1 MB. */
    public static final int MAX_SCRIPT_LENGTH = 1024 * 1024;
    /** How long APPLIED/DISMISSED entries are kept for auditing. */
    public static final long TERMINAL_RETENTION_MS = 7L * 24 * 60 * 60 * 1000;
    /** Hard cap of tracked changes to keep the config XML small. */
    public static final int MAX_TRACKED_CHANGES = 500;

    private SyncService() {
    }

    public static void checkAdminPermission() {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
    }

    public static WorkflowJob findJob(String fullName) {
        if (fullName == null || fullName.trim().isEmpty()) {
            return null;
        }
        return Jenkins.get().getItemByFullName(fullName.trim(), WorkflowJob.class);
    }

    /**
     * @return the inline script of the job, or null when the definition is not
     *         inline (e.g. Pipeline script from SCM).
     */
    public static String currentScript(WorkflowJob job) {
        FlowDefinition def = job.getDefinition();
        if (def instanceof CpsFlowDefinition) {
            return ((CpsFlowDefinition) def).getScript();
        }
        return null;
    }

    public static String definitionType(WorkflowJob job) {
        FlowDefinition def = job.getDefinition();
        if (def instanceof CpsFlowDefinition) {
            return "inline";
        }
        if (def instanceof CpsScmFlowDefinition) {
            return "scm";
        }
        return def == null ? "none" : def.getClass().getSimpleName();
    }

    public static boolean isSandbox(WorkflowJob job) {
        FlowDefinition def = job.getDefinition();
        return def instanceof CpsFlowDefinition ? ((CpsFlowDefinition) def).isSandbox() : true;
    }

    public static JSONObject describeJob(WorkflowJob job) {
        String script = currentScript(job);
        PluginImpl store = PluginImpl.get();
        int pending = store == null ? 0 : store.listForJob(job.getFullName()).size();
        return new JSONObject()
                .element("name", job.getFullName())
                .element("url", Jenkins.get().getRootUrl() + job.getUrl())
                .element("definitionType", definitionType(job))
                .element("scriptHash", script == null ? "" : Util.getDigestOf(script))
                .element("pendingChanges", pending);
    }

    /**
     * Records a local change for review. Idempotent: re-reporting an identical
     * proposed script refreshes the existing entry instead of duplicating it.
     */
    public static JSONObject report(String jobFullName, String proposedScript, String localPath,
                                    String note, String reporterId) {
        checkAdminPermission();
        JSONObject result = new JSONObject();
        if (jobFullName == null || proposedScript == null || proposedScript.isEmpty()) {
            return result.element("status", "ERROR").element("message", "jobFullName and script are required");
        }
        if (proposedScript.length() > MAX_SCRIPT_LENGTH) {
            return result.element("status", "TOO_LARGE")
                    .element("message", "script exceeds " + MAX_SCRIPT_LENGTH + " characters");
        }
        WorkflowJob job = findJob(jobFullName);
        if (job == null) {
            return result.element("status", "JOB_NOT_FOUND")
                    .element("message", "no pipeline job named " + jobFullName);
        }
        String current = currentScript(job);
        if (current == null) {
            return result.element("status", "UNSUPPORTED")
                    .element("message", "job script is not inline (definitionType=" + definitionType(job) + ")");
        }
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return result.element("status", "ERROR").element("message", "plugin not ready");
        }
        String currentHash = Util.getDigestOf(current);
        String proposedHash = Util.getDigestOf(proposedScript);
        if (currentHash.equals(proposedHash)) {
            for (PendingChange c : store.listForJob(job.getFullName())) {
                if (isActionable(c) && proposedHash.equals(c.getProposedHash())) {
                    c.setStatus(ChangeStatus.APPLIED);
                    store.put(c);
                }
            }
            return result.element("status", "UNCHANGED").element("jobFullName", job.getFullName());
        }
        PendingChange change = null;
        for (PendingChange c : store.listForJob(job.getFullName())) {
            if (isActionable(c) && proposedHash.equals(c.getProposedHash())) {
                change = c;
                break;
            }
        }
        boolean created = change == null;
        if (created) {
            change = new PendingChange(job.getFullName(), localPath, currentHash, proposedHash,
                    current, proposedScript, reporterId, note);
        } else {
            change.setLocalPath(localPath);
            change.setNote(note);
            change.setReportedBy(reporterId);
            change.setOldScript(current);
            change.setBaseHash(currentHash);
            change.setStatus(ChangeStatus.PENDING);
        }
        store.put(change);
        store.pruneOldEntries(TERMINAL_RETENTION_MS);
        trimToCap(store);
        JSONArray diff = toJsonLines(DiffService.unifiedDiff(current, proposedScript, 3));
        return result.element("status", "REPORTED").element("id", change.getId())
                .element("jobFullName", job.getFullName()).element("created", created)
                .element("baseHash", currentHash).element("proposedHash", proposedHash)
                .element("unifiedDiff", diff);
    }

    /** Applies a pending change after verifying the Jenkins script is still at the reported base revision. */
    public static JSONObject push(String changeId) {
        checkAdminPermission();
        JSONObject result = new JSONObject();
        PluginImpl store = PluginImpl.get();
        PendingChange change = store == null ? null : store.get(changeId);
        if (change == null) {
            return result.element("status", "NOT_FOUND").element("message", "unknown change id " + changeId);
        }
        result.element("id", change.getId());
        WorkflowJob job = findJob(change.getJobFullName());
        if (job == null) {
            return result.element("status", "JOB_NOT_FOUND").element("message", "job no longer exists");
        }
        String current = currentScript(job);
        if (current == null) {
            return result.element("status", "UNSUPPORTED").element("message", "job script is not inline");
        }
        String currentHash = Util.getDigestOf(current);
        if (!currentHash.equals(change.getBaseHash())) {
            change.setOldScript(current);
            change.setBaseHash(currentHash);
            change.setStatus(ChangeStatus.STALE);
            store.put(change);
            JSONArray diff = toJsonLines(DiffService.unifiedDiff(current, change.getProposedScript(), 3));
            return result.element("status", "STALE").element("jobFullName", job.getFullName())
                    .element("message", "Jenkins-side script changed since the change was reported")
                    .element("unifiedDiff", diff);
        }
        try {
            applyScript(job, change.getProposedScript());
        } catch (IOException e) {
            return result.element("status", "ERROR").element("message", e.getMessage());
        }
        change.setStatus(ChangeStatus.APPLIED);
        store.put(change);
        return result.element("status", "APPLIED").element("jobFullName", job.getFullName());
    }

    /** Direct push: overwrites the Jenkins script with the given content (watcher two-way sync). */
    public static JSONObject pushScript(String jobFullName, String script) {
        checkAdminPermission();
        JSONObject result = new JSONObject();
        if (jobFullName == null || script == null) {
            return result.element("status", "ERROR").element("message", "jobFullName and script are required");
        }
        WorkflowJob job = findJob(jobFullName);
        if (job == null) {
            return result.element("status", "JOB_NOT_FOUND")
                    .element("message", "no pipeline job named " + jobFullName);
        }
        String current = currentScript(job);
        if (current == null) {
            return result.element("status", "UNSUPPORTED")
                    .element("message", "job script is not inline (definitionType=" + definitionType(job) + ")");
        }
        String currentHash = Util.getDigestOf(current);
        String newHash = Util.getDigestOf(script);
        if (currentHash.equals(newHash)) {
            return result.element("status", "UNCHANGED").element("jobFullName", job.getFullName());
        }
        try {
            applyScript(job, script);
        } catch (IOException e) {
            return result.element("status", "ERROR").element("message", e.getMessage());
        }
        reconcileAfterPush(job, newHash);
        return result.element("status", "APPLIED").element("jobFullName", job.getFullName());
    }

    public static JSONObject dismiss(String changeId) {
        checkAdminPermission();
        JSONObject result = new JSONObject();
        PluginImpl store = PluginImpl.get();
        PendingChange change = store == null ? null : store.get(changeId);
        if (change == null) {
            return result.element("status", "NOT_FOUND").element("message", "unknown change id " + changeId);
        }
        change.setStatus(ChangeStatus.DISMISSED);
        store.put(change);
        return result.element("status", "DISMISSED").element("id", change.getId());
    }

    public static void applyScript(WorkflowJob job, String script) throws IOException {
        try {
            job.setDefinition(new CpsFlowDefinition(script, isSandbox(job)));
            job.save();
        } catch (hudson.model.Descriptor.FormException e) {
            throw new IOException("failed to update job definition: " + e.getMessage(), e);
        }
    }

    /** After a direct push, pending entries matching the new script become APPLIED, others go STALE. */
    private static void reconcileAfterPush(WorkflowJob job, String appliedHash) {
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return;
        }
        for (PendingChange c : store.listForJob(job.getFullName())) {
            if (!isActionable(c)) {
                continue;
            }
            if (appliedHash.equals(c.getProposedHash())) {
                c.setStatus(ChangeStatus.APPLIED);
            } else {
                c.setStatus(ChangeStatus.STALE);
            }
            store.put(c);
        }
    }

    private static boolean isActionable(PendingChange c) {
        return c.getStatus() == ChangeStatus.PENDING || c.getStatus() == ChangeStatus.STALE;
    }

    private static JSONArray toJsonLines(List<String> lines) {
        JSONArray arr = new JSONArray();
        for (String line : lines) {
            arr.add(line);
        }
        return arr;
    }

    private static void trimToCap(PluginImpl store) {
        while (store.size() > MAX_TRACKED_CHANGES) {
            PendingChange oldestTerminal = null;
            for (PendingChange c : store.list()) {
                boolean terminal = c.getStatus() == ChangeStatus.APPLIED || c.getStatus() == ChangeStatus.DISMISSED;
                if (terminal && (oldestTerminal == null || c.getReportedAt() < oldestTerminal.getReportedAt())) {
                    oldestTerminal = c;
                }
            }
            if (oldestTerminal == null) {
                break;
            }
            store.remove(oldestTerminal.getId());
        }
    }

    public static String currentUserId() {
        User user = User.current();
        return user == null ? "anonymous" : user.getId();
    }
}

package io.jenkins.plugins.pipelinesync;

import hudson.model.Descriptor;
import hudson.model.Item;
import hudson.model.TopLevelItemDescriptor;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.logging.Logger;
import jenkins.model.Jenkins;
import jenkins.model.ModifiableTopLevelItemGroup;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsScmFlowDefinition;
import org.jenkinsci.plugins.workflow.flow.FlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;

/**
 * Business logic shared by the REST API and the web UI. Every mutating entry
 * point verifies that the current user has Jenkins.ADMINISTER.
 *
 * <p>All read-modify-write sequences are serialized by {@link #MUTATION_LOCK}
 * so that concurrent report/push/dismiss requests cannot create duplicates or
 * overwrite each other's state.</p>
 */
public final class SyncService {

    private static final Logger LOGGER = Logger.getLogger(SyncService.class.getName());

    /** Refuse scripts larger than 1 MB. */
    public static final int MAX_SCRIPT_LENGTH = 1024 * 1024;
    /** Maximum length of a job full name. */
    public static final int MAX_JOB_NAME_LENGTH = 256;
    /** Maximum stored length of the local path metadata. */
    public static final int MAX_LOCAL_PATH_LENGTH = 2048;
    /** Maximum stored length of the free-form note metadata. */
    public static final int MAX_NOTE_LENGTH = 4000;
    /** Maximum size of an incoming JSON request body (2 MB). */
    public static final int MAX_REQUEST_BODY_BYTES = 2 * 1024 * 1024;
    /** Safety cap for all stored script snapshots (characters, roughly bytes for ASCII). */
    public static final long MAX_TOTAL_SCRIPT_CHARS = 64L * 1024 * 1024;

    /**
     * Package-visible seam used by tests to exercise the total-storage cap
     * without allocating 64 MB of script text. Production never changes it.
     */
    static long totalScriptLimit = MAX_TOTAL_SCRIPT_CHARS;
    /** How long APPLIED/DISMISSED entries are kept for auditing. */
    public static final long TERMINAL_RETENTION_MS = 7L * 24 * 60 * 60 * 1000;
    /** Hard cap of tracked changes to keep the config XML small. */
    public static final int MAX_TRACKED_CHANGES = 500;

    static final Object MUTATION_LOCK = new Object();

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

    /**
     * SHA-256 lowercase hex over UTF-8 bytes, matching the PowerShell watcher.
     * (hudson.Util.getDigestOf uses MD5 and must not be used for conflict hashes.)
     */
    public static String scriptHash(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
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

    /** Admin-only paged export of inline pipeline scripts, ordered by job full name. */
    public static JSONObject export(String cursor, int limit) {
        checkAdminPermission();
        if (limit < 1 || limit > 100) {
            return error("BAD_REQUEST", "limit must be between 1 and 100");
        }
        String after = null;
        if (cursor != null && !cursor.isEmpty()) {
            try {
                byte[] decoded = Base64.getUrlDecoder().decode(cursor);
                after = new String(decoded, StandardCharsets.UTF_8);
                if (after.isEmpty()) {
                    return error("BAD_REQUEST", "invalid cursor");
                }
            } catch (IllegalArgumentException e) {
                return error("BAD_REQUEST", "invalid cursor");
            }
        }
        List<WorkflowJob> all = new ArrayList<>(Jenkins.get().getAllItems(WorkflowJob.class));
        all.sort(Comparator.comparing(WorkflowJob::getFullName));
        List<WorkflowJob> inline = new ArrayList<>();
        JSONArray unsupported = new JSONArray();
        for (WorkflowJob job : all) {
            if (currentScript(job) == null) {
                unsupported.add(new JSONObject()
                        .element("jobFullName", job.getFullName())
                        .element("definitionType", definitionType(job)));
            } else {
                inline.add(job);
            }
        }
        JSONArray jobs = new JSONArray();
        boolean more = false;
        for (WorkflowJob job : inline) {
            if (after != null && job.getFullName().compareTo(after) <= 0) {
                continue;
            }
            if (jobs.size() >= limit) {
                more = true;
                break;
            }
            String script = currentScript(job);
            jobs.add(new JSONObject()
                    .element("jobFullName", job.getFullName())
                    .element("url", rootUrl() + job.getUrl())
                    .element("sandbox", isSandbox(job))
                    .element("scriptHash", scriptHash(script))
                    .element("script", script));
        }
        String nextCursor = null;
        if (more && jobs.size() > 0) {
            String last = jobs.getJSONObject(jobs.size() - 1).getString("jobFullName");
            nextCursor = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(last.getBytes(StandardCharsets.UTF_8));
        }
        return new JSONObject()
                .element("jobs", jobs)
                .element("nextCursor", nextCursor == null ? net.sf.json.JSONNull.getInstance() : nextCursor)
                .element("totalInline", inline.size())
                .element("unsupported", unsupported);
    }

    /** Admin-only import of one inline job script, optionally creating missing jobs under existing folders. */
    public static JSONObject importScript(String jobFullName, String script, boolean createMissing,
                                          boolean dryRun, boolean skipValidation) {
        checkAdminPermission();
        JSONObject invalid = validateJobAndScript(jobFullName, script);
        if (invalid != null) {
            return invalid;
        }
        String actorId = currentUserId();
        String name = jobFullName.trim();
        synchronized (MUTATION_LOCK) {
            PluginImpl store = PluginImpl.get();
            if (store == null) {
                return error("ERROR", "plugin not ready");
            }
            Item existing = Jenkins.get().getItemByFullName(name);
            if (existing != null) {
                if (!(existing instanceof WorkflowJob)) {
                    return unsupported(name, createMissing ? "job-exists-not-pipeline" : "not-pipeline",
                            "target exists and is not a pipeline job");
                }
                WorkflowJob job = (WorkflowJob) existing;
                String current = currentScript(job);
                if (current == null) {
                    return unsupported(name, "non-inline",
                            "job script is not inline (definitionType=" + definitionType(job) + ")");
                }
                String oldHash = scriptHash(current);
                String newHash = scriptHash(script);
                boolean sandbox = isSandbox(job);
                JSONObject base = new JSONObject().element("jobFullName", job.getFullName());
                if (oldHash.equals(newHash)) {
                    if (dryRun) {
                        return base.element("status", "DRY_RUN").element("action", "unchanged")
                                .element("oldHash", oldHash).element("newHash", newHash)
                                .element("sandbox", sandbox).element("validationSkipped", false);
                    }
                    return base.element("status", "UNCHANGED").element("action", "unchanged")
                            .element("oldHash", oldHash).element("newHash", newHash)
                            .element("sandbox", sandbox).element("validationSkipped", false);
                }
                JSONObject validation = validateScriptOrFail(script, skipValidation);
                if (validation != null) {
                    return validation.element("jobFullName", job.getFullName());
                }
                if (dryRun) {
                    return base.element("status", "DRY_RUN").element("action", "update")
                            .element("oldHash", oldHash).element("newHash", newHash)
                            .element("sandbox", sandbox).element("validationSkipped", skipValidation);
                }
                PluginImpl.ActionSnapshot snapshot = store.captureState();
                try {
                    applyScript(job, script);
                } catch (IOException e) {
                    rollbackJobScriptBestEffort(job, current);
                    return error("ERROR", e.getMessage());
                }
                reconcileAfterPush(store, job, newHash);
                ensureBaselineNoSave(store, job.getFullName(), current);
                ScriptVersion version = appendVersionNoSave(store, job.getFullName(), script,
                        actorId, "import", skipValidation, null);
                try {
                    store.save();
                } catch (IOException e) {
                    store.restoreState(snapshot);
                    rollbackJobScriptBestEffort(job, current);
                    return error("ERROR", "script imported but failed to persist state: " + e.getMessage());
                }
                LOGGER.info(() -> "Script Sync: user=" + actorId + " imported update for job "
                        + job.getFullName() + " source=import old=" + oldHash + " new=" + newHash
                        + " version=" + version.getId() + " validationSkipped=" + skipValidation);
                return base.element("status", "APPLIED").element("action", "updated")
                        .element("oldHash", oldHash).element("newHash", newHash).element("sandbox", sandbox)
                        .element("validationSkipped", skipValidation).element("historyVersionId", version.getId());
            }
            if (!createMissing) {
                JSONObject result = new JSONObject().element("jobFullName", name)
                        .element("reason", "job-not-found");
                if (dryRun) {
                    return result.element("status", "DRY_RUN").element("action", "skip")
                            .element("validationSkipped", false);
                }
                return result.element("status", "SKIPPED");
            }
            String parentName = name.contains("/") ? name.substring(0, name.lastIndexOf('/')) : "";
            String leaf = name.contains("/") ? name.substring(name.lastIndexOf('/') + 1) : name;
            Object parentItem = parentName.isEmpty() ? Jenkins.get()
                    : Jenkins.get().getItemByFullName(parentName);
            if (parentItem == null) {
                return unsupported(name, "parent-folder-not-found", "parent folder does not exist: " + parentName);
            }
            if (!(parentItem instanceof ModifiableTopLevelItemGroup)) {
                return unsupported(name, "parent-folder-not-modifiable", "parent is not a modifiable folder");
            }
            if (leaf.isEmpty() || leaf.equals(".") || leaf.equals("..")) {
                return error("BAD_REQUEST", "invalid job leaf name");
            }
            JSONObject validation = validateScriptOrFail(script, skipValidation);
            if (validation != null) {
                return validation.element("jobFullName", name);
            }
            if (dryRun) {
                return new JSONObject().element("status", "DRY_RUN").element("action", "create")
                        .element("jobFullName", name).element("newHash", scriptHash(script))
                        .element("sandbox", true).element("validationSkipped", skipValidation);
            }
            ModifiableTopLevelItemGroup parentGroup = (ModifiableTopLevelItemGroup) parentItem;
            TopLevelItemDescriptor descriptor = Jenkins.get().getDescriptorByType(WorkflowJob.DescriptorImpl.class);
            if (descriptor == null) {
                return error("ERROR", "WorkflowJob descriptor unavailable");
            }
            PluginImpl.ActionSnapshot snapshot = store.captureState();
            WorkflowJob created = null;
            try {
                created = (WorkflowJob) parentGroup.createProject(descriptor, leaf, true);
                created.setDefinition(new CpsFlowDefinition(script, true));
                created.save();
            } catch (IOException | Descriptor.FormException | RuntimeException e) {
                if (created != null) {
                    try {
                        created.delete();
                    } catch (IOException | InterruptedException ignored) {
                        LOGGER.warning(() -> "Script Sync: failed to delete new job after create error");
                    }
                }
                return error("ERROR", "failed to create job: " + e.getMessage());
            }
            String newHash = scriptHash(script);
            String createdName = created.getFullName();
            reconcileAfterPush(store, created, newHash);
            ScriptVersion version = appendVersionNoSave(store, createdName, script,
                    actorId, "import", skipValidation, null);
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(snapshot);
                try {
                    created.delete();
                } catch (IOException | InterruptedException ignored) {
                    LOGGER.warning(() -> "Script Sync: failed to delete new job after persistence failure");
                }
                return error("ERROR", "job created but failed to persist state: " + e.getMessage());
            }
            LOGGER.info(() -> "Script Sync: user=" + actorId + " imported new job " + createdName
                    + " source=import new=" + newHash + " version=" + version.getId()
                    + " validationSkipped=" + skipValidation);
            return new JSONObject().element("status", "APPLIED").element("action", "created")
                    .element("jobFullName", createdName).element("newHash", newHash)
                    .element("sandbox", true).element("validationSkipped", skipValidation)
                    .element("historyVersionId", version.getId());
        }
    }

    private static JSONObject unsupported(String jobFullName, String reason, String message) {
        return new JSONObject().element("status", "UNSUPPORTED")
                .element("jobFullName", jobFullName)
                .element("reason", reason)
                .element("message", message);
    }

    /** Admin-only retained version metadata for one job (scripts omitted). */
    public static JSONObject history(String jobFullName) {
        checkAdminPermission();
        if (jobFullName == null || jobFullName.trim().isEmpty()) {
            return error("BAD_REQUEST", "job parameter is required");
        }
        String name = jobFullName.trim();
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return error("ERROR", "plugin not ready");
        }
        Item item = Jenkins.get().getItemByFullName(name);
        boolean jobExists = item != null;
        List<ScriptVersion> versions = store.listHistory(name);
        if (!jobExists && versions.isEmpty()) {
            return error("NOT_FOUND", "no job or history named " + name);
        }
        String defType = item instanceof WorkflowJob ? definitionType((WorkflowJob) item)
                : (item == null ? "missing" : "not-pipeline");
        JSONArray arr = new JSONArray();
        for (ScriptVersion v : versions) {
            arr.add(new JSONObject()
                    .element("id", v.getId())
                    .element("revision", v.getRevision())
                    .element("scriptHash", v.getScriptHash())
                    .element("actor", v.getActor())
                    .element("timestamp", v.getTimestamp())
                    .element("source", v.getSource())
                    .element("validationSkipped", v.isValidationSkipped())
                    .element("rollbackOfVersionId", v.getRollbackOfVersionId() == null
                            ? net.sf.json.JSONNull.getInstance() : v.getRollbackOfVersionId())
                    .element("scriptChars", v.getScriptChars()));
        }
        return new JSONObject().element("jobFullName", name).element("jobExists", jobExists)
                .element("definitionType", defType).element("versions", arr);
    }

    /** Applies a retained script version as a new history version, preserving sandbox. */
    public static JSONObject rollback(String versionId, String jobFullName, boolean skipValidation) {
        checkAdminPermission();
        String actorId = currentUserId();
        synchronized (MUTATION_LOCK) {
            JSONObject result = new JSONObject();
            PluginImpl store = PluginImpl.get();
            ScriptVersion target = store == null ? null : store.findHistoryVersion(versionId);
            if (target == null) {
                return error("NOT_FOUND", "unknown or pruned history version " + versionId);
            }
            if (jobFullName != null && !jobFullName.trim().isEmpty()
                    && !jobFullName.trim().equals(target.getJobFullName())) {
                return error("NOT_FOUND", "history version does not belong to job " + jobFullName);
            }
            WorkflowJob job = findJob(target.getJobFullName());
            if (job == null) {
                return result.element("status", "JOB_NOT_FOUND")
                        .element("message", "job no longer exists: " + target.getJobFullName());
            }
            String current = currentScript(job);
            if (current == null) {
                return result.element("status", "UNSUPPORTED")
                        .element("message", "job script is not inline (definitionType=" + definitionType(job) + ")");
            }
            String oldHash = scriptHash(current);
            if (oldHash.equals(target.getScriptHash())) {
                return result.element("status", "UNCHANGED").element("jobFullName", job.getFullName())
                        .element("rolledBackTo", target.getId());
            }
            JSONObject validation = validateScriptOrFail(target.getScript(), skipValidation);
            if (validation != null) {
                return validation.element("jobFullName", job.getFullName());
            }
            PluginImpl.ActionSnapshot snapshot = store.captureState();
            try {
                applyScript(job, target.getScript());
            } catch (IOException e) {
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR").element("message", e.getMessage());
            }
            reconcileAfterPush(store, job, target.getScriptHash());
            ensureBaselineNoSave(store, job.getFullName(), current);
            ScriptVersion created = appendVersionNoSave(store, job.getFullName(), target.getScript(),
                    actorId, "rollback", skipValidation, target.getId());
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(snapshot);
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR")
                        .element("message", "rollback applied but failed to persist state: " + e.getMessage());
            }
            LOGGER.info(() -> "Script Sync: user=" + actorId + " rolled back job " + job.getFullName()
                    + " source=rollback old=" + oldHash + " new=" + target.getScriptHash()
                    + " targetVersion=" + target.getId() + " version=" + created.getId()
                    + " validationSkipped=" + skipValidation);
            return result.element("status", "APPLIED").element("jobFullName", job.getFullName())
                    .element("historyVersionId", created.getId())
                    .element("newHash", target.getScriptHash())
                    .element("rolledBackTo", target.getId())
                    .element("validationSkipped", skipValidation);
        }
    }

    /** Admin-only update of history retention limits; prunes existing history immediately. */
    public static JSONObject updateHistorySettings(String maxVersionsRaw, String maxTotalCharsRaw,
                                                    String retentionDaysRaw) {
        checkAdminPermission();
        synchronized (MUTATION_LOCK) {
            int maxVersions;
            long maxTotalChars;
            int retentionDays;
            try {
                maxVersions = Integer.parseInt(maxVersionsRaw == null ? "" : maxVersionsRaw.trim());
                maxTotalChars = Long.parseLong(maxTotalCharsRaw == null ? "" : maxTotalCharsRaw.trim());
                retentionDays = Integer.parseInt(retentionDaysRaw == null ? "" : retentionDaysRaw.trim());
            } catch (NumberFormatException e) {
                return error("BAD_REQUEST", "history limits must be integers");
            }
            if (maxVersions < PluginImpl.MIN_HISTORY_MAX_VERSIONS_PER_JOB
                    || maxVersions > PluginImpl.MAX_HISTORY_MAX_VERSIONS_PER_JOB) {
                return error("BAD_REQUEST", "historyMaxVersionsPerJob must be between "
                        + PluginImpl.MIN_HISTORY_MAX_VERSIONS_PER_JOB + " and "
                        + PluginImpl.MAX_HISTORY_MAX_VERSIONS_PER_JOB);
            }
            if (maxTotalChars < PluginImpl.MIN_HISTORY_MAX_TOTAL_CHARS
                    || maxTotalChars > PluginImpl.MAX_HISTORY_MAX_TOTAL_CHARS) {
                return error("BAD_REQUEST", "historyMaxTotalChars must be between "
                        + PluginImpl.MIN_HISTORY_MAX_TOTAL_CHARS + " and "
                        + PluginImpl.MAX_HISTORY_MAX_TOTAL_CHARS);
            }
            if (retentionDays < PluginImpl.MIN_HISTORY_RETENTION_DAYS
                    || retentionDays > PluginImpl.MAX_HISTORY_RETENTION_DAYS) {
                return error("BAD_REQUEST", "historyRetentionDays must be between "
                        + PluginImpl.MIN_HISTORY_RETENTION_DAYS + " and "
                        + PluginImpl.MAX_HISTORY_RETENTION_DAYS);
            }
            PluginImpl store = PluginImpl.get();
            if (store == null) {
                return error("ERROR", "plugin not ready");
            }
            PluginImpl.ActionSnapshot snapshot = store.captureState();
            store.setHistoryLimitsNoSave(maxVersions, maxTotalChars, retentionDays);
            store.pruneHistoryNoSave(null, System.currentTimeMillis());
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(snapshot);
                return error("ERROR", "failed to persist history settings: " + e.getMessage());
            }
            return new JSONObject().element("status", "OK")
                    .element("historyMaxVersionsPerJob", maxVersions)
                    .element("historyMaxTotalChars", maxTotalChars)
                    .element("historyRetentionDays", retentionDays);
        }
    }

    public static JSONObject describeJob(WorkflowJob job) {
        String script = currentScript(job);
        PluginImpl store = PluginImpl.get();
        List<PendingChange> actionable = store == null
                ? java.util.Collections.emptyList()
                : store.listActionableForJob(job.getFullName());
        JSONArray changes = new JSONArray();
        for (PendingChange c : actionable) {
            changes.add(new JSONObject()
                    .element("id", c.getId())
                    .element("status", c.getStatus().name())
                    .element("proposedHash", c.getProposedHash())
                    .element("baseHash", c.getBaseHash()));
        }
        return new JSONObject()
                .element("name", job.getFullName())
                .element("url", rootUrl() + job.getUrl())
                .element("definitionType", definitionType(job))
                .element("scriptHash", script == null ? "" : scriptHash(script))
                .element("pendingChanges", actionable.size())
                .element("actionableChanges", changes);
    }

    private static String rootUrl() {
        String root = null;
        try {
            root = Jenkins.get().getRootUrlFromRequest();
        } catch (RuntimeException ignored) {
            // Called outside a request handling thread (e.g. from tests or background work).
        }
        if (root == null) {
            root = Jenkins.get().getRootUrl();
        }
        if (root == null) {
            return "/";
        }
        return root.endsWith("/") ? root : root + "/";
    }

    /**
     * Validates the common job/script input for report and direct push.
     *
     * @return an error result, or null when the input is valid.
     */
    private static JSONObject validateJobAndScript(String jobFullName, String script) {
        if (jobFullName == null || jobFullName.trim().isEmpty() || script == null || script.isEmpty()) {
            return error("ERROR", "jobFullName and script are required");
        }
        if (jobFullName.trim().length() > MAX_JOB_NAME_LENGTH) {
            return error("ERROR", "jobFullName exceeds " + MAX_JOB_NAME_LENGTH + " characters");
        }
        if (script.trim().isEmpty()) {
            return error("ERROR", "script must not be blank");
        }
        if (script.length() > MAX_SCRIPT_LENGTH) {
            return error("TOO_LARGE", "script exceeds " + MAX_SCRIPT_LENGTH + " characters");
        }
        return null;
    }

    private static JSONObject validationFailure(ScriptValidator.Result result) {
        return new JSONObject()
                .element("status", "VALIDATION_FAILED")
                .element("message", "script validation failed: " + result.summary())
                .element("errors", result.errorsJson())
                .element("validationSkipped", false);
    }

    /** Returns null when validation passes or is skipped; otherwise a VALIDATION_FAILED response. */
    static JSONObject validateScriptOrFail(String script, boolean skipValidation) {
        if (skipValidation) {
            return null;
        }
        ScriptValidator.Result result = ScriptValidator.validate(script);
        return result.isValid() ? null : validationFailure(result);
    }

    /** Records the original Jenkins script once per job with the fixed system actor. */
    private static boolean ensureBaselineNoSave(PluginImpl store, String jobFullName, String script) {
        if (store == null || script == null || !store.listHistory(jobFullName).isEmpty()) {
            return false;
        }
        ScriptVersion version = new ScriptVersion(
                jobFullName, 1L, script, "system", "baseline", false, null);
        store.addHistoryVersionNoSave(version);
        store.pruneHistoryNoSave(version.getId(), System.currentTimeMillis());
        return true;
    }

    /** Appends one applied version and prunes with the new version protected. */
    private static ScriptVersion appendVersionNoSave(PluginImpl store, String jobFullName, String script,
                                                      String actor, String source, boolean validationSkipped,
                                                      String rollbackOfVersionId) {
        long nextRevision = 1L;
        for (ScriptVersion existing : store.listHistory(jobFullName)) {
            nextRevision = Math.max(nextRevision, existing.getRevision() + 1L);
        }
        ScriptVersion version = new ScriptVersion(jobFullName, nextRevision, script, actor, source,
                validationSkipped, rollbackOfVersionId);
        store.addHistoryVersionNoSave(version);
        store.pruneHistoryNoSave(version.getId(), System.currentTimeMillis());
        return version;
    }

    /** Best-effort job restore after a store save failure. */
    private static void rollbackJobScriptBestEffort(WorkflowJob job, String previousScript) {
        if (job == null || previousScript == null) {
            return;
        }
        try {
            applyScript(job, previousScript);
        } catch (IOException e) {
            LOGGER.warning(() -> "Script Sync: failed to roll back job " + job.getFullName()
                    + " after persistence failure: " + e.getMessage());
        }
    }

    /**
     * Admin-only wrapper kept for existing callers and tests.
     */
    public static JSONObject report(String jobFullName, String proposedScript, String localPath,
                                    String note, String reporterId) {
        checkAdminPermission();
        return reportAs(SyncActor.admin(reporterId), jobFullName, proposedScript, localPath, note);
    }

    /**
     * Records a local change for review for an already authenticated actor.
     * Idempotent per reporter: re-reporting an identical proposed script as the
     * same authenticated reporter refreshes that reporter's existing entry
     * instead of duplicating it. A different actor reporting the same proposed
     * script leaves the original entry and its attribution untouched.
     *
     * <p>For device actors, revocation is checked under
     * {@link SyncAuthService#DEVICE_LOCK} while {@link #MUTATION_LOCK} is held,
     * before the change is computed and saved. Because DEVICE_LOCK stays held
     * until after {@code store.save()}, revocation cannot interleave with the
     * check or the save. Revocation only takes DEVICE_LOCK and the store
     * monitor, so this lock order cannot deadlock.</p>
     */
    static JSONObject reportAs(SyncActor actor, String jobFullName, String proposedScript,
                               String localPath, String note) {
        return reportAs(actor, jobFullName, proposedScript, localPath, note, null, null, null);
    }

    /**
     * Report overload carrying optional Git review metadata (branch, commit SHA,
     * pull request URL). Values are validated and stored on the pending change.
     */
    static JSONObject reportAs(SyncActor actor, String jobFullName, String proposedScript,
                               String localPath, String note, String branch, String commitSha,
                               String pullRequestUrl) {
        JSONObject invalid = validateJobAndScript(jobFullName, proposedScript);
        if (invalid != null) {
            return invalid;
        }
        if (actor == null) {
            return error("FORBIDDEN", "authentication required");
        }
        if (actor.isDevice() && !actor.isJobAllowed(jobFullName.trim())) {
            return error("FORBIDDEN", "device token is not scoped for job " + jobFullName.trim());
        }
        String cleanBranch;
        String cleanCommit;
        String cleanPrUrl;
        try {
            cleanBranch = normalizeBranch(branch);
            cleanCommit = normalizeCommitSha(commitSha);
            cleanPrUrl = normalizePullRequestUrl(pullRequestUrl);
        } catch (IllegalArgumentException e) {
            return error("BAD_REQUEST", e.getMessage());
        }
        synchronized (MUTATION_LOCK) {
            if (actor.isDevice()) {
                synchronized (SyncAuthService.DEVICE_LOCK) {
                    if (!SyncAuthService.isDeviceActiveLocked(actor.getDeviceId())) {
                        return new JSONObject().element("status", "UNAUTHORIZED")
                                .element("message", "device is no longer active");
                    }
                    return reportLocked(actor, jobFullName, proposedScript, localPath, note,
                            cleanBranch, cleanCommit, cleanPrUrl);
                }
            }
            return reportLocked(actor, jobFullName, proposedScript, localPath, note,
                    cleanBranch, cleanCommit, cleanPrUrl);
        }
    }

    private static String normalizeBranch(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String value = raw.trim();
        if (value.length() > 200) {
            throw new IllegalArgumentException("branch exceeds 200 characters");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                throw new IllegalArgumentException("branch must not contain control characters");
            }
        }
        return value;
    }

    private static String normalizeCommitSha(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (value.length() < 7 || value.length() > 64) {
            throw new IllegalArgumentException("commitSha must be 7 to 64 hex characters");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                throw new IllegalArgumentException("commitSha must be 7 to 64 hex characters");
            }
        }
        return value;
    }

    private static String normalizePullRequestUrl(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        String value = raw.trim();
        if (value.length() > 512) {
            throw new IllegalArgumentException("pullRequestUrl exceeds 512 characters");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c) || Character.isWhitespace(c)) {
                throw new IllegalArgumentException("pullRequestUrl must not contain whitespace or control characters");
            }
        }
        try {
            java.net.URI uri = java.net.URI.create(value);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
            if (!("http".equals(scheme) || "https".equals(scheme)) || uri.getHost() == null) {
                throw new IllegalArgumentException("pullRequestUrl must be an http(s) URL");
            }
        } catch (IllegalArgumentException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("pullRequestUrl")) {
                throw e;
            }
            throw new IllegalArgumentException("pullRequestUrl must be a valid http(s) URL");
        }
        return value;
    }

    /**
     * Finds a job on behalf of an actor. Device actors are authorized by their
     * token rather than Jenkins item permissions, so only this lookup runs with
     * SYSTEM's read context. This helper must never call admin checks or
     * admin-only entry points.
     */
    private static WorkflowJob findJobForActor(SyncActor actor, String jobFullName) {
        if (actor.isDevice() || !actor.isAdmin()) {
            try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
                return findJob(jobFullName);
            }
        }
        return findJob(jobFullName);
    }

    /** Report body. Caller holds MUTATION_LOCK (and DEVICE_LOCK for devices). */
    private static JSONObject reportLocked(SyncActor actor, String jobFullName, String proposedScript,
                                           String localPath, String note, String branch,
                                           String commitSha, String pullRequestUrl) {
        String reporterId = actor.getReportedBy();
        JSONObject result = new JSONObject();
        WorkflowJob job = findJobForActor(actor, jobFullName);
        if (job == null) {
            return result.element("status", "JOB_NOT_FOUND")
                    .element("message", "no pipeline job named " + jobFullName);
        }
        if (actor.isDevice() && !actor.isJobAllowed(job.getFullName())) {
            return error("FORBIDDEN", "device token is not scoped for job " + job.getFullName());
        }
        if (!actor.isDevice() && !actor.isAdmin() && !SyncPermissions.canConfigure(actor, job)) {
            return error("FORBIDDEN", "Item/Configure permission is required for job " + job.getFullName());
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
        boolean baselineNeeded = store.listHistory(job.getFullName()).isEmpty();
        String currentHash = scriptHash(current);
        String proposedHash = scriptHash(proposedScript);
        if (currentHash.equals(proposedHash)) {
            PluginImpl.ActionSnapshot snapshot = store.captureState();
            boolean modified = false;
            for (PendingChange c : store.listForJob(job.getFullName())) {
                if (PluginImpl.isActionable(c) && proposedHash.equals(c.getProposedHash())) {
                    markTerminal(c, ChangeStatus.APPLIED);
                    store.putNoSave(c);
                    modified = true;
                }
            }
            if (baselineNeeded) {
                ensureBaselineNoSave(store, job.getFullName(), current);
                modified = true;
            }
            if (modified) {
                try {
                    store.save();
                } catch (IOException e) {
                    store.restoreState(snapshot);
                    return result.element("status", "ERROR")
                            .element("message", "failed to persist state: " + e.getMessage());
                }
            }
            return result.element("status", "UNCHANGED").element("jobFullName", job.getFullName());
        }
        PendingChange change = null;
        PendingChange foreign = null;
        for (PendingChange c : store.listForJob(job.getFullName())) {
            if (!PluginImpl.isActionable(c) || !proposedHash.equals(c.getProposedHash())) {
                continue;
            }
            if (reporterId.equals(c.getReportedBy())) {
                change = c;
                break;
            }
            if (foreign == null) {
                foreign = c;
            }
        }
        if (change == null && foreign != null) {
            // Another reporter already proposed this exact script. Keep that
            // entry and its attribution untouched: only its original reporter
            // may refresh it. Return the existing pending change as-is.
            if (baselineNeeded) {
                PluginImpl.ActionSnapshot snapshot = store.captureState();
                ensureBaselineNoSave(store, job.getFullName(), current);
                try {
                    store.save();
                } catch (IOException e) {
                    store.restoreState(snapshot);
                    return result.element("status", "ERROR")
                            .element("message", "failed to persist state: " + e.getMessage());
                }
            }
            JSONArray diff = toJsonLines(DiffService.unifiedDiff(current, proposedScript, 3));
            return result.element("status", "REPORTED").element("id", foreign.getId())
                    .element("jobFullName", job.getFullName()).element("created", false)
                    .element("rebased", false)
                    .element("baseHash", currentHash).element("proposedHash", proposedHash)
                    .element("unifiedDiff", diff);
        }
        boolean created = change == null;
        boolean rebased = false;
        PluginImpl.ActionSnapshot snapshot = store.captureState();
        store.pruneOldEntries(TERMINAL_RETENTION_MS);
        store.trimTerminalToSize(MAX_TRACKED_CHANGES - (created ? 1 : 0));
        if (created) {
            if (store.size() >= MAX_TRACKED_CHANGES) {
                store.restoreState(snapshot);
                return result.element("status", "LIMIT_REACHED")
                        .element("message", "too many tracked changes (limit " + MAX_TRACKED_CHANGES
                                + "); resolve or dismiss pending changes first");
            }
            long addedChars = (long) current.length() + (long) proposedScript.length();
            if (store.totalScriptChars() + addedChars > MAX_TOTAL_SCRIPT_CHARS) {
                store.restoreState(snapshot);
                return result.element("status", "TOO_LARGE")
                        .element("message", "stored script snapshots exceed the plugin storage limit");
            }
            change = new PendingChange(job.getFullName(), truncate(localPath, MAX_LOCAL_PATH_LENGTH),
                    currentHash, proposedHash, current, proposedScript, reporterId,
                    truncate(note, MAX_NOTE_LENGTH));
            change.setBranch(branch);
            change.setCommitSha(commitSha);
            change.setPullRequestUrl(pullRequestUrl);
        } else {
            // Refresh mutates both stored script snapshots. Enforce the same
            // total-storage cap as the create path before touching the entry,
            // so an oversized refresh cannot exceed MAX_TOTAL_SCRIPT_CHARS.
            long oldChars = 0L;
            if (change.getOldScript() != null) {
                oldChars += change.getOldScript().length();
            }
            if (change.getProposedScript() != null) {
                oldChars += change.getProposedScript().length();
            }
            long addedChars = (long) current.length() + (long) proposedScript.length();
            if (store.totalScriptChars() - oldChars + addedChars > totalScriptLimit) {
                store.restoreState(snapshot);
                return result.element("status", "TOO_LARGE")
                        .element("message", "stored script snapshots exceed the plugin storage limit");
            }
            rebased = change.getStatus() == ChangeStatus.STALE;
            change.setLocalPath(truncate(localPath, MAX_LOCAL_PATH_LENGTH));
            change.setNote(truncate(note, MAX_NOTE_LENGTH));
            change.setBranch(branch);
            change.setCommitSha(commitSha);
            change.setPullRequestUrl(pullRequestUrl);
            change.setReportedBy(reporterId);
            change.setOldScript(current);
            change.setBaseHash(currentHash);
            change.setProposedScript(proposedScript);
            change.setReportedAt(System.currentTimeMillis());
            change.setStatus(ChangeStatus.PENDING);
        }
        store.putNoSave(change);
        if (baselineNeeded) {
            ensureBaselineNoSave(store, job.getFullName(), current);
        }
        try {
            store.save();
        } catch (IOException e) {
            store.restoreState(snapshot);
            return result.element("status", "ERROR")
                    .element("message", "failed to persist state: " + e.getMessage());
        }
        JSONArray diff = toJsonLines(DiffService.unifiedDiff(current, proposedScript, 3));
        String changeId = change.getId();
        LOGGER.info(() -> "Script Sync: " + actor.getAuditLabel() + " reported change " + changeId
                + " for job " + job.getFullName() + " base=" + currentHash + " proposed=" + proposedHash);
        return result.element("status", "REPORTED").element("id", changeId)
                .element("jobFullName", job.getFullName()).element("created", created)
                .element("rebased", rebased)
                .element("baseHash", currentHash).element("proposedHash", proposedHash)
                .element("branch", branch == null ? net.sf.json.JSONNull.getInstance() : branch)
                .element("commitSha", commitSha == null ? net.sf.json.JSONNull.getInstance() : commitSha)
                .element("pullRequestUrl", pullRequestUrl == null
                        ? net.sf.json.JSONNull.getInstance() : pullRequestUrl)
                .element("unifiedDiff", diff);
    }

    /** Applies a pending change after verifying the Jenkins script is still at the reported base revision. */
    public static JSONObject push(String changeId) {
        checkAdminPermission();
        return push(changeId, false);
    }

    public static JSONObject push(String changeId, boolean skipValidation) {
        checkAdminPermission();
        return pushInternal(SyncActor.admin(currentUserId()), changeId, skipValidation);
    }

    /** Non-admin or admin push authorized by Item.CONFIGURE for the change's job. */
    public static JSONObject pushForActor(SyncActor actor, String changeId, boolean skipValidation) {
        if (actor == null || actor.isDevice()) {
            return error("FORBIDDEN", "push requires an admin or item-scoped Jenkins user");
        }
        return pushInternal(actor, changeId, skipValidation);
    }

    private static JSONObject pushInternal(SyncActor actor, String changeId, boolean skipValidation) {
        String actorId = actor.getUserId() == null ? currentUserId() : actor.getUserId();
        synchronized (MUTATION_LOCK) {
            JSONObject result = new JSONObject();
            PluginImpl store = PluginImpl.get();
            PendingChange change = store == null ? null : store.get(changeId);
            if (change == null) {
                return result.element("status", "NOT_FOUND").element("message", "unknown change id " + changeId);
            }
            result.element("id", change.getId());
            if (!PluginImpl.isActionable(change)) {
                return result.element("status", "NOT_ACTIONABLE")
                        .element("message", "change is already " + change.getStatus());
            }
            WorkflowJob job = findJobForActor(actor, change.getJobFullName());
            if (job == null) {
                return result.element("status", "JOB_NOT_FOUND").element("message", "job no longer exists");
            }
            if (!actor.isAdmin() && !SyncPermissions.canConfigure(actor, job)) {
                return result.element("status", "FORBIDDEN")
                        .element("message", "Item/Configure permission is required for job " + job.getFullName());
            }
            String current = currentScript(job);
            if (current == null) {
                return result.element("status", "UNSUPPORTED").element("message", "job script is not inline");
            }
            String currentHash = scriptHash(current);
            PluginImpl.ActionSnapshot snapshot = store.captureState();
            if (!currentHash.equals(change.getBaseHash())) {
                // Keep oldScript as the reported base for three-way merge; only
                // the observed base hash and status move forward.
                change.setBaseHash(currentHash);
                change.setStatus(ChangeStatus.STALE);
                store.putNoSave(change);
                try {
                    store.save();
                } catch (IOException e) {
                    store.restoreState(snapshot);
                    return result.element("status", "ERROR")
                            .element("message", "failed to persist state: " + e.getMessage());
                }
                JSONArray diff = toJsonLines(DiffService.unifiedDiff(current, change.getProposedScript(), 3));
                return result.element("status", "STALE").element("jobFullName", job.getFullName())
                        .element("message", "Jenkins-side script changed since the change was reported;"
                                + " use three-way merge to resolve")
                        .element("unifiedDiff", diff);
            }
            JSONObject validation = validateScriptOrFail(change.getProposedScript(), skipValidation);
            if (validation != null) {
                return validation.element("id", change.getId()).element("jobFullName", job.getFullName());
            }
            String oldHash = change.getBaseHash();
            String newHash = change.getProposedHash();
            String appliedScript = change.getProposedScript();
            try {
                applyScript(job, appliedScript);
            } catch (IOException e) {
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR").element("message", e.getMessage());
            }
            markTerminal(change, ChangeStatus.APPLIED);
            store.putNoSave(change);
            reconcileAfterPush(store, job, newHash);
            ensureBaselineNoSave(store, job.getFullName(), current);
            ScriptVersion version = appendVersionNoSave(store, job.getFullName(), appliedScript,
                    actorId, "push", skipValidation, null);
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(snapshot);
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR")
                        .element("message", "script applied but failed to persist state: " + e.getMessage());
            }
            LOGGER.info(() -> "Script Sync: " + actor.getAuditLabel() + " pushed change " + change.getId()
                    + " to job " + job.getFullName() + " source=push old=" + oldHash + " new=" + newHash
                    + " version=" + version.getId() + " validationSkipped=" + skipValidation);
            return result.element("status", "APPLIED").element("jobFullName", job.getFullName())
                    .element("historyVersionId", version.getId())
                    .element("validationSkipped", skipValidation);
        }
    }

    /** Direct push: overwrites the Jenkins script with the given content (watcher two-way sync). */
    public static JSONObject pushScript(String jobFullName, String script) {
        checkAdminPermission();
        return pushScript(jobFullName, script, false);
    }

    public static JSONObject pushScript(String jobFullName, String script, boolean skipValidation) {
        checkAdminPermission();
        return pushScriptInternal(SyncActor.admin(currentUserId()), jobFullName, script,
                skipValidation, null);
    }

    /** Admin direct push with optimistic concurrency check against a previously observed base hash. */
    public static JSONObject pushScript(String jobFullName, String script, boolean skipValidation,
                                        String expectedBaseHash) {
        checkAdminPermission();
        return pushScriptInternal(SyncActor.admin(currentUserId()), jobFullName, script,
                skipValidation, expectedBaseHash);
    }

    /** Direct push for an item-scoped Jenkins user with optional optimistic concurrency. */
    public static JSONObject pushScriptForActor(SyncActor actor, String jobFullName, String script,
                                                boolean skipValidation, String expectedBaseHash) {
        if (actor == null || actor.isDevice()) {
            return error("FORBIDDEN", "direct push requires an admin or item-scoped Jenkins user");
        }
        return pushScriptInternal(actor, jobFullName, script, skipValidation, expectedBaseHash);
    }

    private static JSONObject pushScriptInternal(SyncActor actor, String jobFullName, String script,
                                                 boolean skipValidation, String expectedBaseHash) {
        JSONObject invalid = validateJobAndScript(jobFullName, script);
        if (invalid != null) {
            return invalid;
        }
        String actorId = actor.getUserId() == null ? currentUserId() : actor.getUserId();
        synchronized (MUTATION_LOCK) {
            JSONObject result = new JSONObject();
            WorkflowJob job = findJobForActor(actor, jobFullName);
            if (job == null) {
                return result.element("status", "JOB_NOT_FOUND")
                        .element("message", "no pipeline job named " + jobFullName);
            }
            if (!actor.isAdmin() && !SyncPermissions.canConfigure(actor, job)) {
                return result.element("status", "FORBIDDEN")
                        .element("message", "Item/Configure permission is required for job " + job.getFullName());
            }
            String current = currentScript(job);
            if (current == null) {
                return result.element("status", "UNSUPPORTED")
                        .element("message", "job script is not inline (definitionType=" + definitionType(job) + ")");
            }
            String currentHash = scriptHash(current);
            String newHash = scriptHash(script);
            if (currentHash.equals(newHash)) {
                return result.element("status", "UNCHANGED").element("jobFullName", job.getFullName())
                        .element("scriptHash", currentHash);
            }
            String expected = expectedBaseHash == null ? null : expectedBaseHash.trim();
            if (expected != null && !expected.isEmpty() && !expected.equals(currentHash)) {
                return result.element("status", "CONFLICT").element("jobFullName", job.getFullName())
                        .element("message", "Jenkins-side script changed since the base hash was observed")
                        .element("currentHash", currentHash).element("expectedBaseHash", expected);
            }
            JSONObject validation = validateScriptOrFail(script, skipValidation);
            if (validation != null) {
                return validation.element("jobFullName", job.getFullName());
            }
            PluginImpl store = PluginImpl.get();
            if (store == null) {
                return result.element("status", "ERROR").element("message", "plugin not ready");
            }
            PluginImpl.ActionSnapshot snapshot = store.captureState();
            try {
                applyScript(job, script);
            } catch (IOException e) {
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR").element("message", e.getMessage());
            }
            boolean alreadyTracked = store.listActionableForJob(job.getFullName()).stream()
                    .anyMatch(c -> newHash.equals(c.getProposedHash()));
            reconcileAfterPush(store, job, newHash);
            if (!alreadyTracked) {
                store.pruneOldEntries(TERMINAL_RETENTION_MS);
                if (store.size() < MAX_TRACKED_CHANGES) {
                    PendingChange applied = new PendingChange(job.getFullName(), "", currentHash, newHash,
                            null, null, actorId, "Direct script update");
                    markTerminal(applied, ChangeStatus.APPLIED);
                    store.putNoSave(applied);
                }
            }
            ensureBaselineNoSave(store, job.getFullName(), current);
            ScriptVersion version = appendVersionNoSave(store, job.getFullName(), script,
                    actorId, "direct-push", skipValidation, null);
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(snapshot);
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR")
                        .element("message", "script applied but failed to persist state: " + e.getMessage());
            }
            LOGGER.info(() -> "Script Sync: " + actor.getAuditLabel() + " direct-pushed job " + job.getFullName()
                    + " source=direct-push old=" + currentHash + " new=" + newHash
                    + " version=" + version.getId() + " validationSkipped=" + skipValidation);
            return result.element("status", "APPLIED").element("jobFullName", job.getFullName())
                    .element("historyVersionId", version.getId())
                    .element("validationSkipped", skipValidation)
                    .element("scriptHash", newHash);
        }
    }

    /** Validates a script without touching any job. */
    public static JSONObject validateForActor(SyncActor actor, String jobFullName, String script) {
        if (script == null || script.trim().isEmpty()) {
            return error("BAD_REQUEST", "script is required");
        }
        if (script.length() > MAX_SCRIPT_LENGTH) {
            return error("TOO_LARGE", "script exceeds " + MAX_SCRIPT_LENGTH + " characters");
        }
        if (actor == null || actor.isDevice()) {
            return error("FORBIDDEN", "validation requires an admin or item-scoped Jenkins user");
        }
        if (!actor.isAdmin()) {
            if (jobFullName == null || jobFullName.trim().isEmpty()) {
                return error("FORBIDDEN", "jobFullName is required for non-admin validation");
            }
            WorkflowJob job = findJobForActor(actor, jobFullName.trim());
            if (job == null || !SyncPermissions.canConfigure(actor, job)) {
                return error("FORBIDDEN", "Item/Configure permission is required for job " + jobFullName.trim());
            }
        }
        ScriptValidator.Result result = ScriptValidator.validate(script);
        JSONObject out = new JSONObject().element("status", "OK").element("valid", result.isValid())
                .element("declarative", result.isDeclarative())
                .element("errors", result.errorsJson());
        if (!result.isValid()) {
            out.element("message", "script validation failed: " + result.summary());
        }
        return out;
    }

    /**
     * Preview a three-way merge for a pending change: base=reported old script,
     * local=proposed script, remote=current Jenkins script.
     */
    public static JSONObject mergePreview(String changeId) {
        checkAdminPermission();
        JSONObject result = new JSONObject();
        PluginImpl store = PluginImpl.get();
        PendingChange change = store == null ? null : store.get(changeId);
        if (change == null) {
            return result.element("status", "NOT_FOUND").element("message", "unknown change id " + changeId);
        }
        if (!PluginImpl.isActionable(change)) {
            return result.element("status", "NOT_ACTIONABLE")
                    .element("message", "change is already " + change.getStatus());
        }
        WorkflowJob job = findJob(change.getJobFullName());
        if (job == null) {
            return result.element("status", "JOB_NOT_FOUND").element("message", "job no longer exists");
        }
        String current = currentScript(job);
        if (current == null) {
            return result.element("status", "UNSUPPORTED").element("message", "job script is not inline");
        }
        String base = change.getOldScript() == null ? "" : change.getOldScript();
        String local = change.getProposedScript() == null ? "" : change.getProposedScript();
        MergeService.Result merge = MergeService.merge(base, local, current);
        return result.element("status", "OK").element("id", change.getId())
                .element("jobFullName", job.getFullName())
                .element("changeStatus", change.getStatus().name())
                .element("baseHash", scriptHash(base))
                .element("localHash", scriptHash(local))
                .element("remoteHash", scriptHash(current))
                .element("baseMatchesRemote", base.equals(current))
                .element("localMatchesRemote", local.equals(current))
                .element("conflictCount", merge.getConflicts().size())
                .element("conflicts", conflictsJson(merge))
                .element("merged", merge.getMerged())
                .element("mergedHash", scriptHash(merge.getMerged()));
    }

    private static JSONArray conflictsJson(MergeService.Result merge) {
        JSONArray arr = new JSONArray();
        for (MergeService.Conflict conflict : merge.getConflicts()) {
            arr.add(new JSONObject()
                    .element("index", conflict.getIndex())
                    .element("baseStartLine", conflict.getBaseStartLine())
                    .element("baseEndLine", conflict.getBaseEndLine())
                    .element("base", toJsonLines(conflict.getBaseLines()))
                    .element("local", toJsonLines(conflict.getLocalLines()))
                    .element("remote", toJsonLines(conflict.getRemoteLines())));
        }
        return arr;
    }

    /**
     * Applies a three-way merge with one resolution per conflict
     * (local|remote|both|base). Records a merge history version.
     */
    public static JSONObject resolveMerge(String changeId, List<String> resolutions, boolean skipValidation) {
        checkAdminPermission();
        String actorId = currentUserId();
        List<String> choices = new ArrayList<>();
        if (resolutions != null) {
            for (String raw : resolutions) {
                try {
                    choices.add(MergeService.normalizeChoice(raw));
                } catch (IllegalArgumentException e) {
                    return error("BAD_REQUEST", e.getMessage());
                }
            }
        }
        synchronized (MUTATION_LOCK) {
            JSONObject result = new JSONObject();
            PluginImpl store = PluginImpl.get();
            PendingChange change = store == null ? null : store.get(changeId);
            if (change == null) {
                return result.element("status", "NOT_FOUND").element("message", "unknown change id " + changeId);
            }
            result.element("id", change.getId());
            if (!PluginImpl.isActionable(change)) {
                return result.element("status", "NOT_ACTIONABLE")
                        .element("message", "change is already " + change.getStatus());
            }
            WorkflowJob job = findJob(change.getJobFullName());
            if (job == null) {
                return result.element("status", "JOB_NOT_FOUND").element("message", "job no longer exists");
            }
            String current = currentScript(job);
            if (current == null) {
                return result.element("status", "UNSUPPORTED").element("message", "job script is not inline");
            }
            String base = change.getOldScript() == null ? "" : change.getOldScript();
            String local = change.getProposedScript() == null ? "" : change.getProposedScript();
            MergeService.Result merge = MergeService.merge(base, local, current);
            if (merge.getConflicts().size() != choices.size()) {
                return result.element("status", "BAD_REQUEST")
                        .element("message", "resolutions must contain one entry per conflict (expected "
                                + merge.getConflicts().size() + ", got " + choices.size() + ")");
            }
            String merged = merge.render(choices);
            String currentHash = scriptHash(current);
            String mergedHash = scriptHash(merged);
            PluginImpl.ActionSnapshot snapshot = store.captureState();
            if (mergedHash.equals(currentHash)) {
                markTerminal(change, ChangeStatus.APPLIED);
                store.putNoSave(change);
                try {
                    store.save();
                } catch (IOException e) {
                    store.restoreState(snapshot);
                    return result.element("status", "ERROR")
                            .element("message", "failed to persist state: " + e.getMessage());
                }
                return result.element("status", "UNCHANGED").element("jobFullName", job.getFullName())
                        .element("mergedHash", mergedHash);
            }
            JSONObject validation = validateScriptOrFail(merged, skipValidation);
            if (validation != null) {
                return validation.element("id", change.getId()).element("jobFullName", job.getFullName());
            }
            try {
                applyScript(job, merged);
            } catch (IOException e) {
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR").element("message", e.getMessage());
            }
            change.setBaseHash(currentHash);
            change.setProposedHash(mergedHash);
            markTerminal(change, ChangeStatus.APPLIED);
            store.putNoSave(change);
            reconcileAfterPush(store, job, mergedHash);
            ensureBaselineNoSave(store, job.getFullName(), current);
            ScriptVersion version = appendVersionNoSave(store, job.getFullName(), merged,
                    actorId, "merge", skipValidation, null);
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(snapshot);
                rollbackJobScriptBestEffort(job, current);
                return result.element("status", "ERROR")
                        .element("message", "merged script applied but failed to persist state: " + e.getMessage());
            }
            JSONArray choiceArray = new JSONArray();
            for (String choice : choices) {
                choiceArray.add(choice);
            }
            LOGGER.info(() -> "Script Sync: user=" + actorId + " resolved merge for change " + change.getId()
                    + " job=" + job.getFullName() + " source=merge old=" + currentHash + " new=" + mergedHash
                    + " choices=" + choiceArray + " version=" + version.getId()
                    + " validationSkipped=" + skipValidation);
            return result.element("status", "APPLIED").element("jobFullName", job.getFullName())
                    .element("historyVersionId", version.getId())
                    .element("mergedHash", mergedHash)
                    .element("resolutions", choiceArray)
                    .element("validationSkipped", skipValidation);
        }
    }

    /** Admin-only drift alert list and periodic-check status. */
    public static JSONObject driftStatus() {
        checkAdminPermission();
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return error("ERROR", "plugin not ready");
        }
        JSONArray alerts = new JSONArray();
        for (DriftAlert alert : store.listDriftAlerts()) {
            alerts.add(alertJson(alert));
        }
        return new JSONObject().element("status", "OK")
                .element("lastCheckedAt", store.getLastDriftCheckAt())
                .element("intervalMinutes", store.getDriftCheckIntervalMinutes())
                .element("unacknowledged", store.unacknowledgedDriftCount())
                .element("alerts", alerts);
    }

    private static JSONObject alertJson(DriftAlert alert) {
        return new JSONObject()
                .element("id", alert.getId())
                .element("jobFullName", alert.getJobFullName())
                .element("expectedHash", alert.getExpectedHash())
                .element("actualHash", alert.getActualHash())
                .element("detectedAt", alert.getDetectedAt())
                .element("acknowledged", alert.isAcknowledged())
                .element("acknowledgedAt", alert.getAcknowledgedAt())
                .element("acknowledgedBy", alert.getAcknowledgedBy() == null ? "" : alert.getAcknowledgedBy());
    }

    /**
     * Scans every inline job and compares the current script hash with the
     * latest retained history version. On first sight (or out-of-band change)
     * it records a snapshot version when {@code snapshot} is true and creates a
     * deduplicated alert for unrecorded Jenkins-side edits. Caller is
     * responsible for admin/SYSTEM authorization.
     */
    public static JSONObject runDriftCheck(String actorId, boolean snapshot) {
        synchronized (MUTATION_LOCK) {
            PluginImpl store = PluginImpl.get();
            if (store == null) {
                return error("ERROR", "plugin not ready");
            }
            PluginImpl.ActionSnapshot state = store.captureState();
            long now = System.currentTimeMillis();
            List<WorkflowJob> jobs = new ArrayList<>(Jenkins.get().getAllItems(WorkflowJob.class));
            jobs.sort(Comparator.comparing(WorkflowJob::getFullName));
            JSONArray drifts = new JSONArray();
            JSONArray snapshotted = new JSONArray();
            boolean modified = false;
            int checked = 0;
            for (WorkflowJob job : jobs) {
                String script = currentScript(job);
                if (script == null) {
                    continue;
                }
                checked++;
                String jobName = job.getFullName();
                String currentHash = scriptHash(script);
                List<ScriptVersion> history = store.listHistory(jobName);
                ScriptVersion latest = history.isEmpty() ? null : history.get(0);
                if (latest == null) {
                    // First sight always seeds a baseline snapshot so later checks can detect drift.
                    appendVersionNoSave(store, jobName, script, "system", "snapshot", false, null);
                    snapshotted.add(jobName);
                    modified = true;
                    continue;
                }
                String expectedHash = latest.getScriptHash();
                if (currentHash.equals(expectedHash)) {
                    continue;
                }
                boolean newAlert = false;
                if (!store.hasUnacknowledgedDrift(jobName, currentHash)) {
                    store.addDriftAlertNoSave(new DriftAlert(jobName, expectedHash, currentHash, now));
                    newAlert = true;
                    modified = true;
                }
                if (snapshot) {
                    appendVersionNoSave(store, jobName, script, "system", "snapshot", false, null);
                    snapshotted.add(jobName);
                    modified = true;
                }
                drifts.add(new JSONObject().element("jobFullName", jobName)
                        .element("expectedHash", expectedHash)
                        .element("actualHash", currentHash)
                        .element("newAlert", newAlert));
            }
            store.setLastDriftCheckAtNoSave(now);
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(state);
                return error("ERROR", "failed to persist drift check: " + e.getMessage());
            }
            final int checkedCount = checked;
            final int driftCount = drifts.size();
            final int snapshotCount = snapshotted.size();
            LOGGER.info(() -> "Script Sync: drift check actor=" + actorId + " snapshot=" + snapshot
                    + " checked=" + checkedCount + " drifts=" + driftCount
                    + " snapshots=" + snapshotCount);
            return new JSONObject().element("status", "OK").element("checkedAt", now)
                    .element("jobCount", checked).element("driftCount", drifts.size())
                    .element("snapshotCount", snapshotted.size())
                    .element("snapshot", snapshot)
                    .element("drifts", drifts)
                    .element("snapshottedJobs", snapshotted)
                    .element("modified", modified);
        }
    }

    /** Admin-only acknowledgement of one drift alert. */
    public static JSONObject acknowledgeDrift(String alertId, String actorId) {
        checkAdminPermission();
        synchronized (MUTATION_LOCK) {
            PluginImpl store = PluginImpl.get();
            if (store == null) {
                return error("ERROR", "plugin not ready");
            }
            DriftAlert alert = store.findDriftAlert(alertId);
            if (alert == null) {
                return error("NOT_FOUND", "unknown drift alert " + alertId);
            }
            if (alert.isAcknowledged()) {
                return new JSONObject().element("status", "ACKNOWLEDGED").element("id", alert.getId())
                        .element("alreadyAcknowledged", true);
            }
            PluginImpl.ActionSnapshot state = store.captureState();
            alert.setAcknowledgedAt(System.currentTimeMillis());
            alert.setAcknowledgedBy(actorId == null ? "" : actorId);
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(state);
                return error("ERROR", "failed to persist acknowledgement: " + e.getMessage());
            }
            return new JSONObject().element("status", "ACKNOWLEDGED").element("id", alert.getId())
                    .element("alreadyAcknowledged", false);
        }
    }

    /** Admin-only update of the periodic drift/snapshot interval in minutes. */
    public static JSONObject updateDriftSettings(String intervalMinutesRaw) {
        checkAdminPermission();
        int minutes;
        try {
            minutes = Integer.parseInt(intervalMinutesRaw == null ? "" : intervalMinutesRaw.trim());
        } catch (NumberFormatException e) {
            return error("BAD_REQUEST", "driftCheckIntervalMinutes must be an integer");
        }
        if (minutes < PluginImpl.MIN_DRIFT_CHECK_INTERVAL_MINUTES
                || minutes > PluginImpl.MAX_DRIFT_CHECK_INTERVAL_MINUTES) {
            return error("BAD_REQUEST", "driftCheckIntervalMinutes must be between "
                    + PluginImpl.MIN_DRIFT_CHECK_INTERVAL_MINUTES + " and "
                    + PluginImpl.MAX_DRIFT_CHECK_INTERVAL_MINUTES);
        }
        synchronized (MUTATION_LOCK) {
            PluginImpl store = PluginImpl.get();
            if (store == null) {
                return error("ERROR", "plugin not ready");
            }
            PluginImpl.ActionSnapshot state = store.captureState();
            store.setDriftCheckIntervalMinutesNoSave(minutes);
            try {
                store.save();
            } catch (IOException e) {
                store.restoreState(state);
                return error("ERROR", "failed to persist drift settings: " + e.getMessage());
            }
            return new JSONObject().element("status", "OK").element("driftCheckIntervalMinutes", minutes);
        }
    }

    public static JSONObject dismiss(String changeId) {
        checkAdminPermission();
        synchronized (MUTATION_LOCK) {
            JSONObject result = new JSONObject();
            PluginImpl store = PluginImpl.get();
            PendingChange change = store == null ? null : store.get(changeId);
            if (change == null) {
                return result.element("status", "NOT_FOUND").element("message", "unknown change id " + changeId);
            }
            if (!PluginImpl.isActionable(change)) {
                return result.element("status", "NOT_ACTIONABLE")
                        .element("message", "change is already " + change.getStatus());
            }
            String jobName = change.getJobFullName();
            markTerminal(change, ChangeStatus.DISMISSED);
            store.putNoSave(change);
            try {
                store.save();
            } catch (IOException e) {
                return result.element("status", "ERROR")
                        .element("message", "failed to persist state: " + e.getMessage());
            }
            LOGGER.info(() -> "Script Sync: user=" + currentUserId() + " dismissed change " + change.getId()
                    + " for job " + jobName);
            return result.element("status", "DISMISSED").element("id", change.getId());
        }
    }

    public static void applyScript(WorkflowJob job, String script) throws IOException {
        try {
            job.setDefinition(new CpsFlowDefinition(script, isSandbox(job)));
            job.save();
        } catch (hudson.model.Descriptor.FormException e) {
            throw new IOException("failed to update job definition: " + e.getMessage(), e);
        }
    }

    /**
     * After a direct push, pending entries matching the new script become
     * APPLIED, others go STALE. Mutates memory only; caller saves once.
     *
     * @return true when at least one entry changed.
     */
    private static boolean reconcileAfterPush(PluginImpl store, WorkflowJob job, String appliedHash) {
        if (store == null) {
            return false;
        }
        boolean modified = false;
        for (PendingChange c : store.listForJob(job.getFullName())) {
            if (!PluginImpl.isActionable(c)) {
                continue;
            }
            if (appliedHash.equals(c.getProposedHash())) {
                markTerminal(c, ChangeStatus.APPLIED);
            } else {
                c.setStatus(ChangeStatus.STALE);
            }
            store.putNoSave(c);
            modified = true;
        }
        return modified;
    }

    /** Transitions a change to a terminal state and drops large script snapshots. */
    private static void markTerminal(PendingChange change, ChangeStatus status) {
        change.setStatus(status);
        change.setOldScript(null);
        change.setProposedScript(null);
    }

    private static JSONObject error(String status, String message) {
        return new JSONObject().element("status", status).element("message", message);
    }

    private static String truncate(String value, int maxLength) {
        if (value == null || value.length() <= maxLength) {
            return value;
        }
        return value.substring(0, maxLength);
    }

    private static JSONArray toJsonLines(List<String> lines) {
        JSONArray arr = new JSONArray();
        for (String line : lines) {
            arr.add(line);
        }
        return arr;
    }

    public static String currentUserId() {
        User user = User.current();
        return user == null ? "anonymous" : user.getId();
    }
}

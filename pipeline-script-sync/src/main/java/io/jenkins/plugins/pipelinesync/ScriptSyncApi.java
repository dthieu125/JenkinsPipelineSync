package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.model.UnprotectedRootAction;
import hudson.security.ACL;
import hudson.security.ACLContext;
import java.io.IOException;
import java.util.List;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.kohsuke.stapler.StaplerRequest;
import org.kohsuke.stapler.StaplerResponse;
import org.kohsuke.stapler.verb.POST;

/**
 * REST API for the local watcher, mounted at /script-sync-api.
 *
 * <p>Implements {@link UnprotectedRootAction} so Jenkins does not require the
 * global READ permission before dispatcher entry: device tokens and
 * unauthenticated enrollment must reach these endpoints even when anonymous
 * callers have no READ permission. Every endpoint authenticates itself
 * (admin first, then device via {@code X-Script-Sync-Token}); admin-only
 * actions still call {@code checkPermission(ADMINISTER)}.</p>
 *
 * <p>Authentication is resolved admin first (Jenkins session or Basic user
 * plus API token with ADMINISTER), then device via the
 * {@code X-Script-Sync-Token} header. Requests with no usable credentials are
 * denied by Jenkins with its own 403 response. Device tokens are limited to
 * {@code jobs}, {@code status}, {@code pull} and {@code report}.</p>
 */
@Extension
public class ScriptSyncApi implements UnprotectedRootAction {

    @Override
    public String getUrlName() {
        return "script-sync-api";
    }

    @Override
    public String getIconFileName() {
        return null;
    }

    @Override
    public String getDisplayName() {
        return null;
    }

    /** GET /script-sync-api/jobs — all pipeline jobs with their script hashes. */
    public void doJobs(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        List<WorkflowJob> jobs;
        try (ACLContext ignored = itemReadContext(actor)) {
            jobs = Jenkins.get().getAllItems(WorkflowJob.class);
        }
        JSONArray arr = new JSONArray();
        for (WorkflowJob job : jobs) {
            if (!SyncPermissions.canRead(actor, job)) {
                continue;
            }
            arr.add(SyncService.describeJob(job));
        }
        JSONObject body = new JSONObject().element("jobs", arr);
        if (actor.isDevice()) {
            body.element("scope", ScopeMatcher.display(actor.getScopes()));
        }
        respondJson(rsp, 200, body);
    }

    /** GET /script-sync-api/pull?job=... — the current inline script of one job. */
    public void doPull(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        String name = req.getParameter("job");
        WorkflowJob job = findJobForRead(actor, name);
        if (job == null) {
            respondError(rsp, 404, "JOB_NOT_FOUND", "no pipeline job named " + name);
            return;
        }
        if (!SyncPermissions.canRead(actor, job)) {
            respondError(rsp, 403, "FORBIDDEN", "job is outside the caller's scope or permission");
            return;
        }
        String script = SyncService.currentScript(job);
        if (script == null) {
            respondError(rsp, 409, "UNSUPPORTED", "definitionType=" + SyncService.definitionType(job));
            return;
        }
        String hash = SyncService.scriptHash(script);
        if (hash.equals(req.getParameter("ifHash"))) {
            respondJson(rsp, 200, new JSONObject().element("scriptHash", hash).element("unchanged", true));
            return;
        }
        JSONObject body = new JSONObject()
                .element("jobFullName", job.getFullName())
                .element("definitionType", SyncService.definitionType(job))
                .element("sandbox", SyncService.isSandbox(job))
                .element("scriptHash", hash)
                .element("script", script);
        respondJson(rsp, 200, body);
    }

    /** GET /script-sync-api/status?job=... — light-weight state for the watcher. */
    public void doStatus(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        String name = req.getParameter("job");
        WorkflowJob job = findJobForRead(actor, name);
        if (job == null) {
            respondError(rsp, 404, "JOB_NOT_FOUND", "no pipeline job named " + name);
            return;
        }
        if (!SyncPermissions.canRead(actor, job)) {
            respondError(rsp, 403, "FORBIDDEN", "job is outside the caller's scope or permission");
            return;
        }
        respondJson(rsp, 200, SyncService.describeJob(job));
    }

    /** Resolves a job for read endpoints; non-admin/device lookups run under SYSTEM then check permissions. */
    private static WorkflowJob findJobForRead(SyncActor actor, String name) {
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            return SyncService.findJob(name);
        }
    }

    /** GET /script-sync-api/export — paged inline pipeline script export (admin only). */
    public void doExport(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        int limit = 25;
        String rawLimit = req.getParameter("limit");
        if (rawLimit != null && !rawLimit.trim().isEmpty()) {
            try {
                limit = Integer.parseInt(rawLimit.trim());
            } catch (NumberFormatException e) {
                respondError(rsp, 400, "BAD_REQUEST", "limit must be an integer between 1 and 100");
                return;
            }
            if (limit < 1 || limit > 100) {
                respondError(rsp, 400, "BAD_REQUEST", "limit must be between 1 and 100");
                return;
            }
        }
        JSONObject result = SyncService.export(req.getParameter("cursor"), limit);
        respondJson(rsp, statusCodeFor(result), result);
    }

    @POST
    public void doHeartbeat(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) return;
        if (actor.isDevice()) {
            respondError(rsp, 403, "FORBIDDEN", "Use a Jenkins user token");
            return;
        }
        Jenkins.get().checkPermission(Jenkins.READ);
        try {
            JSONObject result = hudson.ExtensionList.lookupSingleton(ConnectionDashboard.class).heartbeat(readJson(req));
            respondJson(rsp, statusCodeFor(result), result);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, "Invalid heartbeat");
        }
    }

    public void doConfigExport(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null || !requireAdmin(actor, rsp)) return;
        rsp.setHeader("Cache-Control", "no-store");
        JSONObject result = PipelineConfig.exportJob(req.getParameter("job"));
        if ("true".equals(req.getParameter("folder")) && "OK".equals(result.optString("status"))) {
            String name = result.getString("jobFullName");
            result = new JSONObject().element("status","OK").element("jobFullName", name)
                    .element("baseHash",result.getString("baseHash"))
                    .element("files",PipelineYaml.files(name,result.getString("xml")));
        }
        respondJson(rsp, statusCodeFor(result), result);
    }

    @POST
    public void doConfigImport(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null || !requireAdmin(actor, rsp)) return;
        rsp.setHeader("Cache-Control", "no-store");
        try {
            JSONObject body = readJson(req);
            JSONObject result = PipelineConfig.prepare(body, booleanField(body, "apply", false));
            respondJson(rsp, statusCodeFor(result), result);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, "Invalid configuration request");
        }
    }

    /** POST /script-sync-api/report — record a local change. */
    @POST
    public void doReport(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        // reportedBy is derived from the authenticated actor; client fields are ignored.
        JSONObject result = SyncService.reportAs(actor,
                p(body, "jobFullName"),
                p(body, "script"),
                p(body, "localPath"),
                p(body, "note"),
                p(body, "branch"),
                p(body, "commitSha"),
                p(body, "pullRequestUrl"));
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** POST /script-sync-api/push — apply pending change by id, or push script directly. */
    @POST
    public void doPush(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (actor.isDevice()) {
            respondError(rsp, 403, "FORBIDDEN",
                    "device tokens cannot perform this action; use an admin session or API token");
            return;
        }
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        String id = p(body, "id");
        JSONObject result;
        boolean skipValidation = isSkipValidation(req);
        if (id != null && !id.isEmpty()) {
            result = actor.isAdmin() ? SyncService.push(id, skipValidation)
                    : SyncService.pushForActor(actor, id, skipValidation);
        } else if (actor.isAdmin()) {
            result = SyncService.pushScript(p(body, "jobFullName"), p(body, "script"),
                    skipValidation, p(body, "baseHash"));
        } else {
            result = SyncService.pushScriptForActor(actor, p(body, "jobFullName"),
                    p(body, "script"), skipValidation, p(body, "baseHash"));
        }
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** POST /script-sync-api/validate — validates a script without touching jobs. */
    @POST
    public void doValidate(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        JSONObject result = SyncService.validateForActor(actor, p(body, "jobFullName"), p(body, "script"));
        respondJson(rsp, statusCodeFor(result), result);
    }

    /**
     * /script-sync-api/merge — GET?id=... previews a three-way merge;
     * POST {id, resolutions:[...]} applies it (admin only).
     */
    public void doMerge(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        if (!"POST".equalsIgnoreCase(req.getMethod())) {
            JSONObject preview = SyncService.mergePreview(req.getParameter("id"));
            respondJson(rsp, statusCodeFor(preview), preview);
            return;
        }
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        java.util.List<String> resolutions = new java.util.ArrayList<>();
        Object raw = body.has("resolutions") ? body.get("resolutions") : null;
        if (raw instanceof JSONArray) {
            JSONArray arr = (JSONArray) raw;
            for (int i = 0; i < arr.size(); i++) {
                Object value = arr.get(i);
                resolutions.add(value == null ? null : String.valueOf(value));
            }
        } else if (raw != null && !(raw instanceof net.sf.json.JSONNull)) {
            resolutions.add(String.valueOf(raw));
        }
        JSONObject result = SyncService.resolveMerge(p(body, "id"), resolutions, isSkipValidation(req));
        respondJson(rsp, statusCodeFor(result), result);
    }

    /**
     * /script-sync-api/drift — GET returns alerts/status; POST accepts
     * {action: check|snapshot|ack|settings} (admin only).
     */
    public void doDrift(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        if (!"POST".equalsIgnoreCase(req.getMethod())) {
            JSONObject status = SyncService.driftStatus();
            respondJson(rsp, statusCodeFor(status), status);
            return;
        }
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        String action = p(body, "action");
        String normalized = action == null ? "" : action.trim().toLowerCase(java.util.Locale.ROOT);
        JSONObject result;
        switch (normalized) {
            case "check":
                result = SyncService.runDriftCheck(SyncService.currentUserId(), false);
                break;
            case "snapshot":
                result = SyncService.runDriftCheck(SyncService.currentUserId(), true);
                break;
            case "ack":
                result = SyncService.acknowledgeDrift(p(body, "alertId"), SyncService.currentUserId());
                break;
            case "settings":
                result = SyncService.updateDriftSettings(p(body, "intervalMinutes"));
                break;
            default:
                result = new JSONObject().element("status", "BAD_REQUEST")
                        .element("message", "action must be check, snapshot, ack or settings");
        }
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** Nested /device/... endpoints. */
    public Object getDynamic(String token) {
        if ("device".equals(token)) {
            return new DeviceEndpoints();
        }
        return null;
    }

    public class DeviceEndpoints {
        @POST
        public void doScope(StaplerRequest req, StaplerResponse rsp) throws IOException {
            handleDeviceScope(req, rsp);
        }
    }

    /** POST /script-sync-api/device/scope (and /deviceScope) — update device scope (admin only). */
    @POST
    public void doDeviceScope(StaplerRequest req, StaplerResponse rsp) throws IOException {
        handleDeviceScope(req, rsp);
    }

    private static void handleDeviceScope(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        Object raw = body.has("scopes") ? body.get("scopes") : body.get("scope");
        String scopeText;
        if (raw instanceof JSONArray) {
            StringBuilder sb = new StringBuilder();
            JSONArray arr = (JSONArray) raw;
            for (int i = 0; i < arr.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                sb.append(arr.getString(i));
            }
            scopeText = sb.toString();
        } else {
            scopeText = p(body, "scopes");
            if (scopeText == null) {
                scopeText = p(body, "scope");
            }
        }
        if (scopeText != null && "null".equals(scopeText)) {
            scopeText = "";
        }
        JSONObject result = SyncAuthService.updateDeviceScopes(
                p(body, "deviceId"), scopeText, SyncService.currentUserId());
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** POST /script-sync-api/import — import one inline job script (admin only). */
    @POST
    public void doImport(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        boolean createMissing;
        boolean dryRun;
        try {
            createMissing = booleanField(body, "createMissing", false);
            dryRun = booleanField(body, "dryRun", false);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        JSONObject result = SyncService.importScript(
                p(body, "jobFullName"), p(body, "script"), createMissing, dryRun, isSkipValidation(req));
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** GET /script-sync-api/history?job=... — retained version metadata (admin only). */
    public void doHistory(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        JSONObject result = SyncService.history(req.getParameter("job"));
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** POST /script-sync-api/rollback — apply a retained version as a new version (admin only). */
    @POST
    public void doRollback(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        JSONObject result = SyncService.rollback(p(body, "versionId"), p(body, "jobFullName"),
                isSkipValidation(req));
        respondJson(rsp, statusCodeFor(result), result);
    }

    private static boolean isSkipValidation(StaplerRequest req) {
        String value = req.getParameter("skipValidation");
        return value != null && "true".equalsIgnoreCase(value.trim());
    }

    private static boolean booleanField(JSONObject body, String key, boolean defaultValue) throws ApiException {
        if (body == null || !body.has(key) || body.get(key) == null) {
            return defaultValue;
        }
        Object value = body.get(key);
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof String) {
            String s = ((String) value).trim();
            if ("true".equalsIgnoreCase(s)) {
                return true;
            }
            if ("false".equalsIgnoreCase(s)) {
                return false;
            }
        }
        throw new ApiException(400, "BAD_REQUEST", key + " must be a boolean");
    }

    /** POST /script-sync-api/dismiss — drop a pending change. */
    @POST
    public void doDismiss(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        JSONObject result = SyncService.dismiss(p(body, "id"));
        respondJson(rsp, statusCodeFor(result), result);
    }

    /**
     * POST /script-sync-api/enroll — exchanges a one-time enrollment code for
     * a per-device token. Unauthenticated by design (the code is the
     * credential) and crumb-exempt via {@link ScriptSyncCrumbExclusion}.
     */
    @POST
    public void doEnroll(StaplerRequest req, StaplerResponse rsp) throws IOException {
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        JSONObject result = SyncAuthService.enroll(
                stringField(body, "code"), stringField(body, "deviceName"), req.getRemoteAddr());
        if ("TOO_MANY_ATTEMPTS".equals(result.optString("status"))) {
            rsp.setHeader("Retry-After", String.valueOf(result.optLong("retryAfterSeconds", 60L)));
        }
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** POST /script-sync-api/revoke — admin-only device revocation. */
    @POST
    public void doRevoke(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncActor actor = resolveActor(req, rsp);
        if (actor == null) {
            return;
        }
        if (!requireAdmin(actor, rsp)) {
            return;
        }
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        JSONObject result = SyncAuthService.revoke(stringField(body, "deviceId"), SyncService.currentUserId());
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** Devices and non-admin Jenkins users get 403 FORBIDDEN on admin-only endpoints. */
    private static boolean requireAdmin(SyncActor actor, StaplerResponse rsp) throws IOException {
        if (actor.isDevice()) {
            respondError(rsp, 403, "FORBIDDEN",
                    "device tokens cannot perform this action; use an admin session or API token");
            return false;
        }
        if (!actor.isAdmin()) {
            respondError(rsp, 403, "FORBIDDEN", "Jenkins.ADMINISTER permission is required");
            return false;
        }
        return true;
    }

    /**
     * Returns a SYSTEM read context for device actors only, so internal job
     * lookup/list calls are not filtered by the anonymous caller's ACL; device
     * actors are authorized for these endpoints by their token. Wrap only job
     * lookup/read calls in this context: it must never surround admin permission
     * checks or admin-only operations. Admin actors get null (no context change).
     */
    private static ACLContext itemReadContext(SyncActor actor) {
        return actor.isDevice() ? ACL.as2(ACL.SYSTEM2) : null;
    }

    /**
     * Resolves an admin (session or Basic API token) first, then a device token.
     * Writes a 401 JSON response for an invalid device token. With no usable
     * credentials (including a blank token header) it lets Jenkins deny the
     * request with its own access-denied response.
     */
    private static SyncActor resolveActor(StaplerRequest req, StaplerResponse rsp) throws IOException {
        try {
            SyncActor actor = SyncAuthService.resolve(req);
            if (actor != null) {
                return actor;
            }
        } catch (SyncAuthService.InvalidTokenException e) {
            respondError(rsp, 401, "UNAUTHORIZED", "invalid or revoked device token");
            return null;
        }
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        return null;
    }

    static int statusCodeFor(JSONObject result) {
        switch (result.optString("status")) {
            case "JOB_NOT_FOUND":
            case "NOT_FOUND":
            case "DEVICE_NOT_FOUND":
                return 404;
            case "UNSUPPORTED":
            case "NOT_ACTIONABLE":
            case "LIMIT_REACHED":
            case "DEVICE_LIMIT_REACHED":
            case "CONFLICT":
                return 409;
            case "TOO_LARGE":
                return 413;
            case "UNAUTHORIZED":
            case "INVALID_CODE":
                return 401;
            case "FORBIDDEN":
                return 403;
            case "TOO_MANY_ATTEMPTS":
                return 429;
            case "VALIDATION_FAILED":
                return 422;
            case "BAD_REQUEST":
                return 400;
            case "ERROR":
                return 500;
            default:
                return 200;
        }
    }

    private static String p(JSONObject body, String key) {
        if (body != null && body.containsKey(key)) {
            Object value = body.get(key);
            return value == null ? null : String.valueOf(value);
        }
        return null;
    }

    private static String stringField(JSONObject body, String key) {
        if (body == null || !body.has(key)) {
            return null;
        }
        Object value = body.get(key);
        return value instanceof String ? (String) value : null;
    }

    private static boolean isJsonContentType(String contentType) {
        String type = contentType.split(";", 2)[0].trim().toLowerCase(java.util.Locale.ROOT);
        return "application/json".equals(type) || type.endsWith("+json");
    }

    private static JSONObject readJson(StaplerRequest req) throws IOException, ApiException {
        String contentType = req.getContentType();
        if (contentType == null || !isJsonContentType(contentType)) {
            throw new ApiException(415, "UNSUPPORTED_MEDIA_TYPE", "Content-Type must be application/json");
        }
        long contentLength = req.getContentLengthLong();
        if (contentLength > SyncService.MAX_REQUEST_BODY_BYTES) {
            drainSlightlyOversizedBody(req, contentLength);
            throw new ApiException(413, "TOO_LARGE",
                    "request body exceeds " + SyncService.MAX_REQUEST_BODY_BYTES + " bytes");
        }
        StringBuilder sb = new StringBuilder();
        char[] buffer = new char[4096];
        int read;
        try (java.io.BufferedReader reader = req.getReader()) {
            while ((read = reader.read(buffer)) != -1) {
                sb.append(buffer, 0, read);
                if (sb.length() > SyncService.MAX_REQUEST_BODY_BYTES) {
                    throw new ApiException(413, "TOO_LARGE",
                            "request body exceeds " + SyncService.MAX_REQUEST_BODY_BYTES + " bytes");
                }
            }
        }
        String text = sb.toString().trim();
        if (text.isEmpty()) {
            return new JSONObject();
        }
        try {
            return JSONObject.fromObject(text);
        } catch (RuntimeException e) {
            throw new ApiException(400, "BAD_REQUEST", "invalid JSON body: " + e.getMessage());
        }
    }

    /**
     * Drains bodies only slightly over the limit before replying 413 so the
     * client can read the response instead of hitting a connection reset while
     * still writing. Huge declared bodies are not drained.
     */
    private static void drainSlightlyOversizedBody(StaplerRequest req, long contentLength) {
        if (contentLength > SyncService.MAX_REQUEST_BODY_BYTES + 64 * 1024) {
            return;
        }
        byte[] buffer = new byte[4096];
        long remaining = contentLength;
        try (java.io.InputStream in = req.getInputStream()) {
            while (remaining > 0) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                if (read < 0) {
                    break;
                }
                remaining -= read;
            }
        } catch (IOException ignored) {
            // Best effort; the 413 response is still returned.
        }
    }

    private static void respondJson(StaplerResponse rsp, int status, JSONObject body) throws IOException {
        rsp.setStatus(status);
        rsp.setContentType("application/json;charset=UTF-8");
        rsp.setHeader("Cache-Control", "no-store");
        rsp.setHeader("X-Content-Type-Options", "nosniff");
        rsp.getWriter().print(body.toString());
        rsp.getWriter().flush();
    }

    private static void respondError(StaplerResponse rsp, int status, String code, String message) throws IOException {
        respondJson(rsp, status, new JSONObject().element("status", code).element("message", message));
    }

    private static final class ApiException extends Exception {
        private final int status;
        private final String code;

        ApiException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }
}

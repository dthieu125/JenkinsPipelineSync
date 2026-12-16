package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.model.RootAction;
import java.io.IOException;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.kohsuke.stapler.StaplerRequest;
import org.kohsuke.stapler.StaplerResponse;
import org.kohsuke.stapler.verb.POST;

/**
 * REST API for the local watcher, mounted at /script-sync-api.
 * Every endpoint requires Jenkins.ADMINISTER; the watcher authenticates with
 * an API token, which also exempts it from CSRF crumb requirements.
 * Mutating endpoints only accept POST and JSON request bodies.
 */
@Extension
public class ScriptSyncApi implements RootAction {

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
    public void doJobs(StaplerResponse rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        JSONArray arr = new JSONArray();
        for (WorkflowJob job : Jenkins.get().getAllItems(WorkflowJob.class)) {
            arr.add(SyncService.describeJob(job));
        }
        respondJson(rsp, 200, new JSONObject().element("jobs", arr));
    }

    /** GET /script-sync-api/pull?job=... — the current inline script of one job. */
    public void doPull(StaplerRequest req, StaplerResponse rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        String name = req.getParameter("job");
        WorkflowJob job = SyncService.findJob(name);
        if (job == null) {
            respondError(rsp, 404, "JOB_NOT_FOUND", "no pipeline job named " + name);
            return;
        }
        String script = SyncService.currentScript(job);
        if (script == null) {
            respondError(rsp, 409, "UNSUPPORTED", "definitionType=" + SyncService.definitionType(job));
            return;
        }
        JSONObject body = new JSONObject()
                .element("jobFullName", job.getFullName())
                .element("definitionType", SyncService.definitionType(job))
                .element("sandbox", SyncService.isSandbox(job))
                .element("scriptHash", SyncService.scriptHash(script))
                .element("script", script);
        respondJson(rsp, 200, body);
    }

    /** GET /script-sync-api/status?job=... — light-weight state for the watcher. */
    public void doStatus(StaplerRequest req, StaplerResponse rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        String name = req.getParameter("job");
        WorkflowJob job = SyncService.findJob(name);
        if (job == null) {
            respondError(rsp, 404, "JOB_NOT_FOUND", "no pipeline job named " + name);
            return;
        }
        respondJson(rsp, 200, SyncService.describeJob(job));
    }

    /** POST /script-sync-api/report — record a local change. */
    @POST
    public void doReport(StaplerRequest req, StaplerResponse rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        JSONObject result = SyncService.report(
                p(body, "jobFullName"),
                p(body, "script"),
                p(body, "localPath"),
                p(body, "note"),
                SyncService.currentUserId());
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** POST /script-sync-api/push — apply pending change by id, or push script directly. */
    @POST
    public void doPush(StaplerRequest req, StaplerResponse rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        JSONObject body;
        try {
            body = readJson(req);
        } catch (ApiException e) {
            respondError(rsp, e.status, e.code, e.getMessage());
            return;
        }
        String id = p(body, "id");
        JSONObject result;
        if (id != null && !id.isEmpty()) {
            result = SyncService.push(id);
        } else {
            result = SyncService.pushScript(p(body, "jobFullName"), p(body, "script"));
        }
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** POST /script-sync-api/dismiss — drop a pending change. */
    @POST
    public void doDismiss(StaplerRequest req, StaplerResponse rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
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

    private static int statusCodeFor(JSONObject result) {
        switch (result.optString("status")) {
            case "JOB_NOT_FOUND":
            case "NOT_FOUND":
                return 404;
            case "UNSUPPORTED":
            case "NOT_ACTIONABLE":
            case "LIMIT_REACHED":
                return 409;
            case "TOO_LARGE":
                return 413;
            case "ERROR":
                return 400;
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

    private static boolean isJsonContentType(String contentType) {
        String type = contentType.split(";", 2)[0].trim().toLowerCase(java.util.Locale.ROOT);
        return "application/json".equals(type) || type.endsWith("+json");
    }

    private static JSONObject readJson(StaplerRequest req) throws IOException, ApiException {
        String contentType = req.getContentType();
        if (contentType != null && !contentType.trim().isEmpty() && !isJsonContentType(contentType)) {
            throw new ApiException(415, "UNSUPPORTED_MEDIA_TYPE", "Content-Type must be application/json");
        }
        if (req.getContentLengthLong() > SyncService.MAX_REQUEST_BODY_BYTES) {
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

    private static void respondJson(StaplerResponse rsp, int status, JSONObject body) throws IOException {
        rsp.setStatus(status);
        rsp.setContentType("application/json;charset=UTF-8");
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

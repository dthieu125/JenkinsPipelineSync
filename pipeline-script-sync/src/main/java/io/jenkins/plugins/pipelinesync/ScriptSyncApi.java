package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.Util;
import hudson.model.RootAction;
import java.io.BufferedReader;
import java.io.IOException;
import jenkins.model.Jenkins;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.kohsuke.stapler.StaplerRequest;
import org.kohsuke.stapler.StaplerResponse;

/**
 * REST API for the local watcher, mounted at /script-sync-api.
 * Every endpoint requires Jenkins.ADMINISTER; the watcher authenticates with
 * an API token, which also exempts it from CSRF crumb requirements.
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
                .element("scriptHash", Util.getDigestOf(script))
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
    public void doReport(StaplerRequest req, StaplerResponse rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        JSONObject body = readJson(req);
        JSONObject result = SyncService.report(
                p(body, req, "jobFullName"),
                p(body, req, "script"),
                p(body, req, "localPath"),
                p(body, req, "note"),
                SyncService.currentUserId());
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** POST /script-sync-api/push — apply pending change by id, or push script directly. */
    public void doPush(StaplerRequest req, StaplerResponse rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        JSONObject body = readJson(req);
        String id = p(body, req, "id");
        JSONObject result;
        if (id != null && !id.isEmpty()) {
            result = SyncService.push(id);
        } else {
            result = SyncService.pushScript(p(body, req, "jobFullName"), p(body, req, "script"));
        }
        respondJson(rsp, statusCodeFor(result), result);
    }

    /** POST /script-sync-api/dismiss — drop a pending change. */
    public void doDismiss(StaplerRequest req, StaplerResponse rsp) throws IOException {
        Jenkins.get().checkPermission(Jenkins.ADMINISTER);
        JSONObject body = readJson(req);
        JSONObject result = SyncService.dismiss(p(body, req, "id"));
        respondJson(rsp, statusCodeFor(result), result);
    }

    private static int statusCodeFor(JSONObject result) {
        switch (result.optString("status")) {
            case "JOB_NOT_FOUND":
                return 404;
            case "UNSUPPORTED":
                return 409;
            case "TOO_LARGE":
                return 413;
            case "NOT_FOUND":
            case "ERROR":
                return 400;
            default:
                return 200;
        }
    }

    private static String p(JSONObject body, StaplerRequest req, String key) {
        if (body != null && body.containsKey(key)) {
            Object value = body.get(key);
            return value == null ? null : String.valueOf(value);
        }
        return req.getParameter(key);
    }

    private static JSONObject readJson(StaplerRequest req) throws IOException {
        String contentType = req.getContentType();
        if (contentType != null && contentType.contains("json")) {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = req.getReader()) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
            }
            String text = sb.toString().trim();
            if (!text.isEmpty()) {
                return JSONObject.fromObject(text);
            }
        }
        return new JSONObject();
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
}


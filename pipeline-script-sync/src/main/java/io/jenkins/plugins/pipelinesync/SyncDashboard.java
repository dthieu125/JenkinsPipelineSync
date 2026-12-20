package io.jenkins.plugins.pipelinesync;

import hudson.Extension;
import hudson.model.ManagementLink;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.ForwardToView;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.HttpResponses;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerRequest;
import org.kohsuke.stapler.StaplerResponse;
import org.kohsuke.stapler.verb.POST;

/**
 * "Manage Jenkins > Script Sync" dashboard listing every tracked change with
 * side-by-side diffs and Push/Dismiss actions.
 */
@Extension
public class SyncDashboard extends ManagementLink {

    public static final String URL = "script-sync";
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

    @Override
    public String getUrlName() {
        return URL;
    }

    @Override
    public String getDisplayName() {
        PluginImpl store = PluginImpl.get();
        int count = store == null ? 0 : store.pendingCount();
        if (count > 0) {
            return "Script Sync (" + count + ")";
        }
        return "Script Sync";
    }

    @Override
    public String getIconFileName() {
        return "symbol-refresh";
    }

    @Override
    public String getDescription() {
        return "Review and apply local pipeline script changes reported by the watcher";
    }

    @Override
    public Category getCategory() {
        return Category.TOOLS;
    }

    public PluginImpl getStore() {
        return PluginImpl.get();
    }

    public static String formatTimestamp(long epochMillis) {
        return TIME_FORMAT.format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()));
    }

    /** Instance wrapper so Jelly can render timestamps without static EL calls. */
    public String formatTime(long epochMillis) {
        return formatTimestamp(epochMillis);
    }

    /** Builds the relative Jenkins job URL with every path segment encoded. */
    public static String jobPath(String jobFullName) {
        if (jobFullName == null || jobFullName.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (String segment : jobFullName.split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            String encoded;
            try {
                encoded = URLEncoder.encode(segment, StandardCharsets.UTF_8.name()).replace("+", "%20");
            } catch (UnsupportedEncodingException e) {
                encoded = segment;
            }
            sb.append("job/").append(encoded).append('/');
        }
        return sb.toString();
    }

    public String getJobUrl(PendingChange change) {
        return jobPath(change.getJobFullName());
    }

    public String getFilter() {
        StaplerRequest req = Stapler.getCurrentRequest();
        String status = req == null ? null : req.getParameter("status");
        if (status == null || status.trim().isEmpty()) {
            return "ALL";
        }
        String upper = status.trim().toUpperCase(Locale.ROOT);
        switch (upper) {
            case "PENDING":
            case "STALE":
            case "APPLIED":
            case "DISMISSED":
                return upper;
            default:
                return "ALL";
        }
    }

    /** Changes to display, optionally filtered by ?status=PENDING|STALE|APPLIED|DISMISSED. */
    public List<PendingChange> getChanges() {
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return java.util.Collections.emptyList();
        }
        String filter = getFilter();
        if ("ALL".equals(filter)) {
            return store.list();
        }
        List<PendingChange> result = new ArrayList<>();
        for (PendingChange c : store.list()) {
            if (filter.equals(c.getStatus().name())) {
                result.add(c);
            }
        }
        return result;
    }

    public int getTotalCount() {
        PluginImpl store = PluginImpl.get();
        return store == null ? 0 : store.size();
    }

    public int getActionableCount() {
        PluginImpl store = PluginImpl.get();
        return store == null ? 0 : store.pendingCount();
    }

    /** Enrolled devices, active first and newest first; empty when the plugin is not ready. */
    public List<SyncDevice> getDevices() {
        PluginImpl store = PluginImpl.get();
        return store == null ? java.util.Collections.<SyncDevice>emptyList() : store.listDevices();
    }

    public int getDeviceLimit() {
        return SyncAuthService.MAX_DEVICES;
    }

    public int getEnrollmentTtlMinutes() {
        return 15;
    }

    /** Jenkins root URL for the current request, always ending with a slash. */
    public String getJenkinsRootUrl() {
        Jenkins jenkins = Jenkins.get();
        String root = jenkins.getRootUrlFromRequest();
        if (root == null || root.isEmpty()) {
            root = jenkins.getRootUrl();
        }
        if (root == null || root.isEmpty()) {
            root = "";
        }
        return root.endsWith("/") ? root : root + "/";
    }

    /** Copy-ready setup command using the root URL without its trailing slash. */
    public String getSetupCommand() {
        String root = getJenkinsRootUrl();
        if (root.endsWith("/")) {
            root = root.substring(0, root.length() - 1);
        }
        return "powershell -ExecutionPolicy Bypass -File .\\watcher\\setup.ps1 -JenkinsUrl \"" + root + "\"";
    }

    /** "Never" for an unused device, otherwise the dashboard timestamp format. */
    public String formatLastUsed(long epochMillis) {
        return epochMillis <= 0 ? "Never" : formatTimestamp(epochMillis);
    }

    public String getResult() {
        StaplerRequest req = Stapler.getCurrentRequest();
        String result = req == null ? null : req.getParameter("result");
        return result == null ? "" : result;
    }

    public String getResultMessage() {
        StaplerRequest req = Stapler.getCurrentRequest();
        String message = req == null ? null : req.getParameter("message");
        return message == null ? "" : message;
    }

    /** Routes /manage/script-sync/change/&lt;id&gt;/ to the diff detail page for one change. */
    public Object getDynamic(String token) {
        if ("change".equals(token)) {
            return new ChangeCollection();
        }
        return null;
    }


    /** Holder object that resolves /manage/script-sync/change/&lt;id&gt;/ by change id. */
    public static class ChangeCollection {
        public ChangeDetail getDynamic(String id) {
            PluginImpl store = PluginImpl.get();
            PendingChange c = store == null ? null : store.get(id);
            return c == null ? null : new ChangeDetail(c);
        }
    }

    @POST
    public void doPrune(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncService.checkAdminPermission();
        PluginImpl store = PluginImpl.get();
        String result = "NOTHING";
        String message = "No expired entries to prune.";
        if (store != null) {
            try {
                if (store.pruneOldEntries(SyncService.TERMINAL_RETENTION_MS)) {
                    store.save();
                    result = "PRUNED";
                    message = "Expired terminal entries removed.";
                }
            } catch (IOException e) {
                result = "ERROR";
                message = "Failed to prune: " + e.getMessage();
            }
        }
        redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", result, message);
    }

    /**
     * POST /manage/script-sync/generateCode — creates a one-time enrollment code
     * and renders it once. The response is marked no-store; the raw code is
     * never persisted or logged.
     */
    @POST
    public HttpResponse doGenerateCode(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncService.checkAdminPermission();
        rsp.setHeader("Cache-Control", "no-store");
        rsp.setHeader("Pragma", "no-cache");
        JSONObject result = SyncAuthService.createEnrollmentCode(SyncService.currentUserId());
        if (!"OK".equals(result.optString("status"))) {
            String message = result.optString("message", "failed to generate enrollment code");
            return HttpResponses.redirectTo(req.getContextPath() + "/manage/" + URL
                    + "/?result=ERROR&message=" + encode(message));
        }
        GeneratedCode view = new GeneratedCode(
                result.getString("code"),
                result.getLong("expiresAt"),
                getJenkinsRootUrl(),
                getSetupCommand());
        return new ForwardToView(view, "index.jelly");
    }

    /**
     * POST /manage/script-sync/revokeDevice — revokes one device and redirects
     * back to the dashboard with a result banner.
     */
    @POST
    public void doRevokeDevice(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncService.checkAdminPermission();
        String deviceId = req.getParameter("deviceId");
        PluginImpl store = PluginImpl.get();
        String lookupId = deviceId == null ? null : deviceId.trim();
        SyncDevice before = store == null || lookupId == null || lookupId.isEmpty()
                ? null : store.findDevice(lookupId);
        JSONObject result = SyncAuthService.revoke(deviceId, SyncService.currentUserId());
        if ("REVOKED".equals(result.optString("status"))) {
            String name = before != null ? before.getName() : lookupId;
            String prefix = result.optBoolean("alreadyRevoked", false)
                    ? "Device was already revoked: " : "Device revoked: ";
            redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "OK", prefix + name);
            return;
        }
        String message = result.optString("message", "");
        if (message.isEmpty()) {
            message = "Failed to revoke device";
        }
        redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "ERROR", message);
    }

    private static void redirect(StaplerResponse rsp, String baseUrl, String result, String message)
            throws IOException {
        String url = baseUrl + "?result=" + encode(result) + "&message=" + encode(message);
        rsp.sendRedirect2(url);
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8.name());
        } catch (UnsupportedEncodingException e) {
            return "";
        }
    }

    /** View model for changeDetail.jelly. */
    public static class ChangeDetail {

        private final PendingChange change;

        public ChangeDetail(PendingChange change) {
            this.change = change;
        }

        public PendingChange getChange() {
            return change;
        }

        public boolean isActionable() {
            return PluginImpl.isActionable(change);
        }

        public List<DiffService.SideBySideRow> getSideBySide() {
            return DiffService.sideBySide(change.getOldScript(), change.getProposedScript());
        }

        public String formatTime(long epochMillis) {
            return formatTimestamp(epochMillis);
        }

        public String getUnified() {
            return String.join("\n", DiffService.unifiedDiff(
                    change.getOldScript(), change.getProposedScript(), 3));
        }

        public String getResult() {
            StaplerRequest req = Stapler.getCurrentRequest();
            String result = req == null ? null : req.getParameter("result");
            return result == null ? "" : result;
        }

        public String getResultMessage() {
            StaplerRequest req = Stapler.getCurrentRequest();
            String message = req == null ? null : req.getParameter("message");
            return message == null ? "" : message;
        }

        @POST
        public void doPush(StaplerRequest req, StaplerResponse rsp) throws IOException {
            SyncService.checkAdminPermission();
            JSONObject result = SyncService.push(change.getId());
            String detailUrl = req.getContextPath() + "/manage/" + URL + "/change/" + change.getId() + "/";
            redirect(rsp, detailUrl, result.optString("status"), result.optString("message"));
        }

        @POST
        public void doDismiss(StaplerRequest req, StaplerResponse rsp) throws IOException {
            SyncService.checkAdminPermission();
            JSONObject result = SyncService.dismiss(change.getId());
            String detailUrl = req.getContextPath() + "/manage/" + URL + "/change/" + change.getId() + "/";
            redirect(rsp, detailUrl, result.optString("status"), result.optString("message"));
        }
    }

    /** View model for the one-time enrollment code page (GeneratedCode/index.jelly). */
    public static class GeneratedCode {

        private final String code;
        private final long expiresAt;
        private final String jenkinsUrl;
        private final String setupCommand;

        public GeneratedCode(String code, long expiresAt, String jenkinsUrl, String setupCommand) {
            this.code = code;
            this.expiresAt = expiresAt;
            this.jenkinsUrl = jenkinsUrl;
            this.setupCommand = setupCommand;
        }

        public String getCode() {
            return code;
        }

        public long getExpiresAt() {
            return expiresAt;
        }

        public String getJenkinsUrl() {
            return jenkinsUrl;
        }

        public String getSetupCommand() {
            return setupCommand;
        }

        public String formatTime(long epochMillis) {
            return formatTimestamp(epochMillis);
        }
    }
}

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
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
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

    public String getJobFilter() {
        StaplerRequest req = Stapler.getCurrentRequest();
        String job = req == null ? null : req.getParameter("job");
        return job == null ? "" : job.trim();
    }

    public String getJobQuery() {
        return getJobFilter().isEmpty() ? "" : "&job=" + encode(getJobFilter());
    }

    public List<PendingChange> getChanges() {
        PluginImpl store = PluginImpl.get();
        return store == null ? java.util.Collections.emptyList() : store.list();
    }

    public long countStatus(List<PendingChange> changes, String status) {
        return changes.stream().filter(c -> status.equals(c.getStatus().name())).count();
    }

    public List<PendingChange> filterChanges(List<PendingChange> changes) {
        String filter = getFilter();
        String job = getJobFilter().toLowerCase(Locale.ROOT);
        List<PendingChange> result = new ArrayList<>();
        for (PendingChange c : changes) {
            if (("ALL".equals(filter) || filter.equals(c.getStatus().name()))
                    && c.getJobFullName().toLowerCase(Locale.ROOT).contains(job)) {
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

    /** Drift alerts newest first; empty when the plugin is not ready. */
    public List<DriftAlert> getDriftAlerts() {
        PluginImpl store = PluginImpl.get();
        return store == null ? java.util.Collections.<DriftAlert>emptyList() : store.listDriftAlerts();
    }

    public int getUnacknowledgedDriftCount() {
        PluginImpl store = PluginImpl.get();
        return store == null ? 0 : store.unacknowledgedDriftCount();
    }

    public int getDriftIntervalMinutes() {
        PluginImpl store = PluginImpl.get();
        return store == null ? PluginImpl.DEFAULT_DRIFT_CHECK_INTERVAL_MINUTES
                : store.getDriftCheckIntervalMinutes();
    }

    public int getDriftMinIntervalMinutes() { return PluginImpl.MIN_DRIFT_CHECK_INTERVAL_MINUTES; }
    public int getDriftMaxIntervalMinutes() { return PluginImpl.MAX_DRIFT_CHECK_INTERVAL_MINUTES; }

    public String formatLastCheck(long epochMillis) {
        return epochMillis <= 0 ? "Never" : formatTimestamp(epochMillis);
    }

    public String getAlertJobUrl(DriftAlert alert) {
        return alert == null ? "" : jobPath(alert.getJobFullName());
    }

    /** First 12 characters of a hash for compact display. */
    public String shortHash(String hash) {
        if (hash == null) {
            return "";
        }
        return hash.length() <= 12 ? hash : hash.substring(0, 12);
    }

    public boolean hasAcknowledgedAt(DriftAlert alert) {
        return alert != null && alert.getAcknowledgedAt() > 0;
    }

    public int getHistoryMaxVersionsPerJob() {
        PluginImpl store = PluginImpl.get();
        return store == null ? PluginImpl.DEFAULT_HISTORY_MAX_VERSIONS_PER_JOB : store.getHistoryMaxVersionsPerJob();
    }

    public long getHistoryMaxTotalChars() {
        PluginImpl store = PluginImpl.get();
        return store == null ? PluginImpl.DEFAULT_HISTORY_MAX_TOTAL_CHARS : store.getHistoryMaxTotalChars();
    }

    public int getHistoryRetentionDays() {
        PluginImpl store = PluginImpl.get();
        return store == null ? PluginImpl.DEFAULT_HISTORY_RETENTION_DAYS : store.getHistoryRetentionDays();
    }

    public int getHistoryMinVersions() { return PluginImpl.MIN_HISTORY_MAX_VERSIONS_PER_JOB; }
    public int getHistoryMaxVersions() { return PluginImpl.MAX_HISTORY_MAX_VERSIONS_PER_JOB; }
    public long getHistoryMinTotalChars() { return PluginImpl.MIN_HISTORY_MAX_TOTAL_CHARS; }
    public long getHistoryMaxTotalCharsLimit() { return PluginImpl.MAX_HISTORY_MAX_TOTAL_CHARS; }
    public int getHistoryMinRetentionDays() { return PluginImpl.MIN_HISTORY_RETENTION_DAYS; }
    public int getHistoryMaxRetentionDays() { return PluginImpl.MAX_HISTORY_RETENTION_DAYS; }

    public static final class HistoryJobRow {
        private final String jobFullName;
        private final int versionCount;
        private final ScriptVersion latest;

        HistoryJobRow(String jobFullName, int versionCount, ScriptVersion latest) {
            this.jobFullName = jobFullName;
            this.versionCount = versionCount;
            this.latest = latest;
        }

        public String getJobFullName() { return jobFullName; }
        public int getVersionCount() { return versionCount; }
        public ScriptVersion getLatest() { return latest; }
    }

    public List<HistoryJobRow> getHistoryJobs() {
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return java.util.Collections.emptyList();
        }
        List<HistoryJobRow> rows = new ArrayList<>();
        for (String job : store.historyJobNames()) {
            List<ScriptVersion> versions = store.listHistory(job);
            if (!versions.isEmpty()) {
                rows.add(new HistoryJobRow(job, versions.size(), versions.get(0)));
            }
        }
        return rows;
    }

    public String getHistoryJobUrl(String jobFullName) {
        return jobPath(jobFullName);
    }

    public String getHistoryUrl(String jobFullName) {
        return "history/?job=" + encode(jobFullName);
    }

    public boolean historyJobExists(String jobFullName) {
        return Jenkins.get().getItemByFullName(jobFullName) != null;
    }

    @POST
    public void doSaveHistorySettings(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncService.checkAdminPermission();
        JSONObject result = SyncService.updateHistorySettings(
                req.getParameter("historyMaxVersionsPerJob"),
                req.getParameter("historyMaxTotalChars"),
                req.getParameter("historyRetentionDays"));
        String status = "OK".equals(result.optString("status")) ? "OK" : "ERROR";
        String message = "OK".equals(status)
                ? "History retention settings saved."
                : result.optString("message", "Failed to save history settings.");
        redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", status, message);
    }

    /** Enrollment-code lifetime in minutes, derived from the authoritative TTL constant. */
    public long getEnrollmentTtlMinutes() {
        return enrollmentTtlMinutes();
    }

    static long enrollmentTtlMinutes() {
        return SyncAuthService.ENROLLMENT_TTL_MS / 60_000L;
    }

    /**
     * Jenkins root URL for the current request, ending with a slash when
     * non-empty; empty when Jenkins has no root URL configured.
     */
    public String getJenkinsRootUrl() {
        Jenkins jenkins = Jenkins.get();
        String root = jenkins.getRootUrlFromRequest();
        if (root == null || root.trim().isEmpty()) {
            root = jenkins.getRootUrl();
        }
        if (root == null || root.trim().isEmpty()) {
            return "";
        }
        root = root.trim();
        return root.endsWith("/") ? root : root + "/";
    }

    /** Copy-ready setup command using the resolved root URL without its trailing slash. */
    public String getSetupCommand() {
        return buildSetupCommand(getJenkinsRootUrl());
    }

    /**
     * Builds the copy-ready PowerShell setup command for one resolved Jenkins
     * URL. The URL is single-quoted (embedded single quotes doubled, the
     * PowerShell escaping rule) so {@code $}, backticks and double quotes stay
     * literal. A blank URL omits {@code -JenkinsUrl} entirely so the wizard
     * prompts for it instead of receiving an empty value.
     */
    static String buildSetupCommand(String jenkinsUrl) {
        String root = jenkinsUrl == null ? "" : jenkinsUrl.trim();
        while (root.endsWith("/")) {
            root = root.substring(0, root.length() - 1);
        }
        String base = "powershell -ExecutionPolicy Bypass -File .\\watcher\\setup.ps1";
        if (root.isEmpty()) {
            return base;
        }
        return base + " -JenkinsUrl '" + root.replace("'", "''") + "'";
    }

    /**
     * Display name for a device: its trimmed name when set, otherwise the
     * short id, the full id, or the supplied fallback. Never returns null.
     */
    static String deviceDisplayName(SyncDevice device, String fallbackId) {
        if (device != null) {
            String name = device.getName();
            if (name != null && !name.trim().isEmpty()) {
                return name.trim();
            }
            String shortId = device.getShortId();
            if (shortId != null && !shortId.trim().isEmpty()) {
                return shortId.trim();
            }
            String id = device.getId();
            if (id != null && !id.trim().isEmpty()) {
                return id.trim();
            }
        }
        if (fallbackId != null && !fallbackId.trim().isEmpty()) {
            return fallbackId.trim();
        }
        return "unknown device";
    }

    /** Jelly wrapper for {@link #deviceDisplayName(SyncDevice, String)}. */
    public String displayName(SyncDevice device) {
        return deviceDisplayName(device, device == null ? null : device.getId());
    }

    /** True when the device carries a real revocation timestamp (not the epoch). */
    public boolean hasRevokedAt(SyncDevice device) {
        return device != null && device.getRevokedAt() > 0;
    }

    /** True when the device carries a non-blank revoking-admin id. */
    public boolean hasRevokedBy(SyncDevice device) {
        return device != null && device.getRevokedBy() != null && !device.getRevokedBy().trim().isEmpty();
    }

    /**
     * Maps a {@code ?result=} value to one fixed alert CSS class. Unknown or
     * attacker-supplied values map to the neutral base style so the parameter
     * is never reflected into the class attribute.
     */
    static String resultAlertClass(String result) {
        if (result == null) {
            return "";
        }
        switch (result.trim().toUpperCase(Locale.ROOT)) {
            case "OK":
            case "PRUNED":
            case "UPDATED":
            case "ACKNOWLEDGED":
                return "script-sync-alert-ok";
            case "APPLIED":
                return "script-sync-alert-applied";
            case "STALE":
                return "script-sync-alert-stale";
            case "DISMISSED":
                return "script-sync-alert-dismissed";
            case "ERROR":
            case "NOT_FOUND":
            case "NOT_ACTIONABLE":
            case "JOB_NOT_FOUND":
            case "UNSUPPORTED":
            case "VALIDATION_FAILED":
            case "BAD_REQUEST":
            case "CONFLICT":
                return "script-sync-alert-error";
            default:
                return "";
        }
    }

    /** Alert CSS class for the current {@code ?result=} parameter. */
    public String getResultClass() {
        return resultAlertClass(getResult());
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
        if ("history".equals(token)) {
            return new History();
        }
        if ("generateCode".equals(token)) {
            // POST matches doGenerateCode before getDynamic is consulted; any
            // other verb lands here and must be 405, not Stapler's default 404.
            StaplerRequest req = Stapler.getCurrentRequest();
            if (req != null && !"POST".equalsIgnoreCase(req.getMethod())) {
                throw HttpResponses.errorWithoutStack(405, "generateCode requires POST");
            }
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

    /** POST /manage/script-sync/saveDeviceScope — updates a device's job/folder scope. */
    @POST
    public void doSaveDeviceScope(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncService.checkAdminPermission();
        String deviceId = req.getParameter("deviceId");
        String scopes = req.getParameter("scopes");
        JSONObject result = SyncAuthService.updateDeviceScopes(deviceId, scopes, SyncService.currentUserId());
        if ("UPDATED".equals(result.optString("status"))) {
            redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "OK",
                    "Device scope updated: " + result.optString("scopes"));
            return;
        }
        String message = result.optString("message", "Failed to update device scope");
        redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "ERROR", message);
    }

    @POST
    public void doDriftCheck(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncService.checkAdminPermission();
        JSONObject result = SyncService.runDriftCheck(SyncService.currentUserId(), false);
        if ("OK".equals(result.optString("status"))) {
            redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "OK",
                    "Drift check complete: " + result.optInt("driftCount") + " drifted job(s).");
            return;
        }
        redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "ERROR",
                result.optString("message", "Drift check failed"));
    }

    @POST
    public void doSnapshot(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncService.checkAdminPermission();
        JSONObject result = SyncService.runDriftCheck(SyncService.currentUserId(), true);
        if ("OK".equals(result.optString("status"))) {
            redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "OK",
                    "Snapshot complete: " + result.optInt("snapshotCount") + " job(s) recorded, "
                            + result.optInt("driftCount") + " drift(s).");
            return;
        }
        redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "ERROR",
                result.optString("message", "Snapshot failed"));
    }

    @POST
    public void doAcknowledgeDrift(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncService.checkAdminPermission();
        JSONObject result = SyncService.acknowledgeDrift(
                req.getParameter("alertId"), SyncService.currentUserId());
        if ("ACKNOWLEDGED".equals(result.optString("status"))) {
            redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "OK", "Drift alert acknowledged.");
            return;
        }
        redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "ERROR",
                result.optString("message", "Failed to acknowledge drift alert"));
    }

    @POST
    public void doSaveDriftSettings(StaplerRequest req, StaplerResponse rsp) throws IOException {
        SyncService.checkAdminPermission();
        JSONObject result = SyncService.updateDriftSettings(req.getParameter("driftCheckIntervalMinutes"));
        if ("OK".equals(result.optString("status"))) {
            redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "OK",
                    "Drift check interval saved.");
            return;
        }
        redirect(rsp, req.getContextPath() + "/manage/" + URL + "/", "ERROR",
                result.optString("message", "Failed to save drift settings"));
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
        JSONObject result = SyncAuthService.createEnrollmentCode(
                SyncService.currentUserId(), req.getParameter("scope"));
        if (!"OK".equals(result.optString("status"))) {
            String message = result.optString("message", "failed to generate enrollment code");
            return HttpResponses.redirectTo(req.getContextPath() + "/manage/" + URL
                    + "/?result=ERROR&message=" + encode(message));
        }
        String jenkinsRootUrl = getJenkinsRootUrl();
        GeneratedCode view = new GeneratedCode(
                result.getString("code"),
                result.getLong("expiresAt"),
                jenkinsRootUrl,
                buildSetupCommand(jenkinsRootUrl),
                result.optString("scopes", ""));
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
            String name = deviceDisplayName(before, lookupId);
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

        public String getListQuery() {
            StaplerRequest req = Stapler.getCurrentRequest();
            if (req == null || req.getParameter("status") == null) {
                return "";
            }
            return "?status=" + encode(req.getParameter("status")) + "&job=" + encode(req.getParameter("job"));
        }

        public ChangeDetail(PendingChange change) {
            this.change = change;
        }

        public PendingChange getChange() {
            return change;
        }

        public boolean isActionable() {
            return PluginImpl.isActionable(change);
        }

        // Terminal changes release their text. Look up exact revisions, never today's job.
        private String snapshot(String text, String hash) {
            if (text != null || hash == null) return text;
            PluginImpl store = PluginImpl.get();
            if (store == null) return null;
            for (ScriptVersion version : store.listHistory(change.getJobFullName())) {
                if (hash.equals(version.getScriptHash())) return version.getScript();
            }
            return null;
        }

        private String before() { return snapshot(change.getOldScript(), change.getBaseHash()); }
        private String after() { return snapshot(change.getProposedScript(), change.getProposedHash()); }
        public boolean isDiffAvailable() { return before() != null && after() != null; }

        public List<DiffService.SideBySideRow> getSideBySide() {
            return DiffService.sideBySide(before(), after());
        }

        private String remoteScript() {
            WorkflowJob job = SyncService.findJob(change.getJobFullName());
            return job == null ? null : SyncService.currentScript(job);
        }

        /** Three-way merge result when Jenkins moved past the reported base; null otherwise. */
        public MergeService.Result getMergeResult() {
            if (!isActionable() || change.getOldScript() == null || change.getProposedScript() == null) {
                return null;
            }
            String remote = remoteScript();
            if (remote == null || change.getOldScript().equals(remote)) {
                return null;
            }
            return MergeService.merge(change.getOldScript(), change.getProposedScript(), remote);
        }

        public boolean isThreeWayAvailable() {
            return getMergeResult() != null;
        }

        public List<MergeService.Conflict> getMergeConflicts() {
            MergeService.Result merge = getMergeResult();
            return merge == null ? java.util.Collections.<MergeService.Conflict>emptyList() : merge.getConflicts();
        }

        public int getMergeConflictCount() {
            return getMergeConflicts().size();
        }

        public String getMergedPreview() {
            MergeService.Result merge = getMergeResult();
            return merge == null ? "" : merge.getMerged();
        }

        @POST
        public void doResolveMerge(StaplerRequest req, StaplerResponse rsp) throws IOException {
            SyncService.checkAdminPermission();
            MergeService.Result merge = getMergeResult();
            List<String> resolutions = new ArrayList<>();
            if (merge != null) {
                for (int i = 0; i < merge.getConflicts().size(); i++) {
                    resolutions.add(req.getParameter("resolution-" + i));
                }
            }
            boolean skipValidation = "true".equalsIgnoreCase(
                    String.valueOf(req.getParameter("skipValidation")).trim());
            JSONObject result = SyncService.resolveMerge(change.getId(), resolutions, skipValidation);
            String detailUrl = req.getContextPath() + "/manage/" + URL + "/change/" + change.getId() + "/";
            redirect(rsp, detailUrl, result.optString("status"), result.optString("message"));
        }

        public String formatTime(long epochMillis) {
            return formatTimestamp(epochMillis);
        }

        public String getUnified() {
            return String.join("\n", DiffService.unifiedDiff(
                    before(), after(), 3));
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

        /** Alert CSS class for the current {@code ?result=} parameter. */
        public String getResultClass() {
            return resultAlertClass(getResult());
        }

        @POST
        public void doPush(StaplerRequest req, StaplerResponse rsp) throws IOException {
            SyncService.checkAdminPermission();
            boolean skipValidation = "true".equalsIgnoreCase(
                    String.valueOf(req.getParameter("skipValidation")).trim());
            JSONObject result = SyncService.push(change.getId(), skipValidation);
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

    /** View model for SyncDashboard/History/index.jelly. */
    public static class History {

        private static String param(String name) {
            StaplerRequest req = Stapler.getCurrentRequest();
            String value = req == null ? null : req.getParameter(name);
            return value == null ? "" : value.trim();
        }

        public String getJobName() {
            return param("job");
        }

        public List<ScriptVersion> getVersions() {
            PluginImpl store = PluginImpl.get();
            String job = getJobName();
            return store == null || job.isEmpty() ? java.util.Collections.emptyList() : store.listHistory(job);
        }

        public boolean isJobExists() {
            String job = getJobName();
            return !job.isEmpty() && Jenkins.get().getItemByFullName(job) != null;
        }

        public WorkflowJob getJob() {
            String job = getJobName();
            return job.isEmpty() ? null : SyncService.findJob(job);
        }

        public String getCurrentScript() {
            WorkflowJob job = getJob();
            return job == null ? null : SyncService.currentScript(job);
        }

        public boolean isCurrentAvailable() {
            return getCurrentScript() != null;
        }

        public String getCurrentHash() {
            String script = getCurrentScript();
            return script == null ? "" : SyncService.scriptHash(script);
        }

        public String getJobUrl() {
            return jobPath(getJobName());
        }

        private ScriptVersion findVersion(String id) {
            if (id == null || id.isEmpty() || "current".equals(id)) {
                return null;
            }
            for (ScriptVersion v : getVersions()) {
                if (id.equals(v.getId())) {
                    return v;
                }
            }
            return null;
        }

        public String getFrom() {
            String requested = param("from");
            if ("current".equals(requested) && isCurrentAvailable()) {
                return "current";
            }
            if (findVersion(requested) != null) {
                return requested;
            }
            List<ScriptVersion> versions = getVersions();
            if (!versions.isEmpty()) {
                return versions.get(0).getId();
            }
            return isCurrentAvailable() ? "current" : "";
        }

        public String getTo() {
            String requested = param("to");
            if ("current".equals(requested) && isCurrentAvailable()) {
                return "current";
            }
            if (findVersion(requested) != null) {
                return requested;
            }
            return isCurrentAvailable() ? "current" : getFrom();
        }

        public String getFromScript() {
            String selection = getFrom();
            if ("current".equals(selection)) {
                String script = getCurrentScript();
                return script == null ? "" : script;
            }
            ScriptVersion v = findVersion(selection);
            return v == null ? "" : v.getScript();
        }

        public String getToScript() {
            String selection = getTo();
            if ("current".equals(selection)) {
                String script = getCurrentScript();
                return script == null ? "" : script;
            }
            ScriptVersion v = findVersion(selection);
            return v == null ? "" : v.getScript();
        }

        public String getUnified() {
            if (getJobName().isEmpty()) {
                return "";
            }
            return String.join("\n", DiffService.unifiedDiff(getFromScript(), getToScript(), 3));
        }

        public List<DiffService.SideBySideRow> getSideBySide() {
            if (getJobName().isEmpty()) {
                return java.util.Collections.emptyList();
            }
            return DiffService.sideBySide(getFromScript(), getToScript());
        }

        public String getResult() {
            return param("result");
        }

        public String getResultMessage() {
            StaplerRequest req = Stapler.getCurrentRequest();
            String message = req == null ? null : req.getParameter("message");
            return message == null ? "" : message;
        }

        public String getResultClass() {
            return resultAlertClass(getResult());
        }

        public String formatTime(long epochMillis) {
            return formatTimestamp(epochMillis);
        }

        public int getHistoryMaxVersionsPerJob() {
            PluginImpl store = PluginImpl.get();
            return store == null ? PluginImpl.DEFAULT_HISTORY_MAX_VERSIONS_PER_JOB
                    : store.getHistoryMaxVersionsPerJob();
        }

        public long getHistoryMaxTotalChars() {
            PluginImpl store = PluginImpl.get();
            return store == null ? PluginImpl.DEFAULT_HISTORY_MAX_TOTAL_CHARS
                    : store.getHistoryMaxTotalChars();
        }

        public int getHistoryRetentionDays() {
            PluginImpl store = PluginImpl.get();
            return store == null ? PluginImpl.DEFAULT_HISTORY_RETENTION_DAYS
                    : store.getHistoryRetentionDays();
        }

        public String escapeJs(String value) {
            return value == null ? "" : value.replace("\\", "\\\\").replace("'", "\\'")
                    .replace("\r", " ").replace("\n", " ");
        }

        @POST
        public void doRollback(StaplerRequest req, StaplerResponse rsp) throws IOException {
            SyncService.checkAdminPermission();
            String job = req.getParameter("jobFullName");
            String versionId = req.getParameter("versionId");
            boolean skip = "true".equalsIgnoreCase(String.valueOf(req.getParameter("skipValidation")).trim());
            JSONObject result = SyncService.rollback(versionId, job, skip);
            String targetJob = job == null ? "" : job.trim();
            String base = req.getContextPath() + "/manage/" + URL + "/history/";
            String url = base + "?job=" + encode(targetJob)
                    + "&result=" + encode(result.optString("status"))
                    + "&message=" + encode(result.optString("message"));
            rsp.sendRedirect2(url);
        }
    }

    /** View model for the one-time enrollment code page (GeneratedCode/index.jelly). */
    public static class GeneratedCode {

        private final String code;
        private final long expiresAt;
        private final String jenkinsUrl;
        private final String setupCommand;
        private final String scopes;

        public GeneratedCode(String code, long expiresAt, String jenkinsUrl, String setupCommand) {
            this(code, expiresAt, jenkinsUrl, setupCommand, "");
        }

        public GeneratedCode(String code, long expiresAt, String jenkinsUrl, String setupCommand,
                             String scopes) {
            this.code = code;
            this.expiresAt = expiresAt;
            this.jenkinsUrl = jenkinsUrl;
            this.setupCommand = setupCommand;
            this.scopes = scopes == null ? "" : scopes;
        }

        /** Canonical scope display for the enrollment code; empty means all jobs. */
        public String getScopes() {
            return scopes;
        }

        public boolean isAllJobsScope() {
            return scopes.isEmpty();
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

        /** Enrollment-code lifetime in minutes, derived from the authoritative TTL constant. */
        public long getEnrollmentTtlMinutes() {
            return enrollmentTtlMinutes();
        }

        public String formatTime(long epochMillis) {
            return formatTimestamp(epochMillis);
        }
    }
}

package io.jenkins.plugins.pipelinesync;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import net.sf.json.JSONObject;
import org.kohsuke.stapler.StaplerRequest;

/**
 * Enrollment code generation, device enrollment, device authentication,
 * revocation, throttling and cleanup. Only SHA-256 hashes of codes and tokens
 * are persisted; raw values exist only in memory and API responses.
 */
public final class SyncAuthService {

    private static final Logger LOGGER = Logger.getLogger(SyncAuthService.class.getName());

    /** Maximum enrolled devices kept in the XML, including revoked entries. */
    public static final int MAX_DEVICES = 100;
    /** Maximum stored device name length. */
    public static final int MAX_DEVICE_NAME_LENGTH = 128;
    /** Enrollment code lifetime: 15 minutes. */
    public static final long ENROLLMENT_TTL_MS = 900_000L;
    /** Failed enrollment attempts allowed per window. */
    public static final int MAX_ENROLLMENT_FAILURES = 10;
    /** Sliding window for the failed-enrollment throttle. */
    public static final long FAILED_ENROLLMENT_WINDOW_MS = 60_000L;
    /** Minimum interval between persisted lastUsedAt updates per device. */
    public static final long LAST_USED_SAVE_INTERVAL_MS = 300_000L;
    /** Device token entropy: 32 bytes = 256 bits. */
    public static final int TOKEN_BYTES = 32;
    /** Enrollment code entropy: 20 bytes = 160 bits. */
    public static final int CODE_BYTES = 20;
    /** Rejects oversized token headers before hashing. */
    public static final int MAX_TOKEN_HEADER_LENGTH = 128;
    /** Maximum accepted device id length (UUIDs are 36 characters). */
    public static final int MAX_DEVICE_ID_LENGTH = 64;
    /** Maximum length of an untrusted value included in an audit log line. */
    private static final int MAX_LOG_VALUE_LENGTH = 128;

    /** HTTP header carrying the device token. */
    public static final String TOKEN_HEADER = "X-Script-Sync-Token";
    /** Raw device token prefix. */
    public static final String TOKEN_PREFIX = "pss_";
    /** Canonical 32-character Crockford Base32 code (no I, L, O, U). */
    static final Pattern CODE_PATTERN = Pattern.compile("^[0-9A-HJKMNP-TV-Z]{32}$");

    private static final char[] CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * Guards multi-step device and enrollment-code mutations and store saves.
     * Lock order: callers may hold SyncService.MUTATION_LOCK, then DEVICE_LOCK,
     * then the PluginImpl store monitor. The store never acquires DEVICE_LOCK.
     */
    static final Object DEVICE_LOCK = new Object();

    private static final Deque<Long> FAILURES = new ArrayDeque<>();
    private static final Map<String, Long> LAST_USED_PERSISTED = new ConcurrentHashMap<>();

    private SyncAuthService() {
    }

    /** Resets in-memory static state (failure window and lastUsed cache); package-private for tests. */
    static void resetForTests() {
        synchronized (DEVICE_LOCK) {
            LAST_USED_PERSISTED.clear();
            FAILURES.clear();
        }
    }

    /** Drops failure timestamps older than the throttle window; caller holds DEVICE_LOCK. */
    private static void pruneFailures(long now) {
        while (!FAILURES.isEmpty() && now - FAILURES.peekFirst() >= FAILED_ENROLLMENT_WINDOW_MS) {
            FAILURES.removeFirst();
        }
    }

    /** Lowercase hex SHA-256 over UTF-8 bytes, matching SyncService.scriptHash. */
    public static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** Decodes a hex string to bytes, or returns null when malformed. */
    static byte[] decodeHex(String hex) {
        if (hex == null || (hex.length() & 1) != 0) {
            return null;
        }
        int n = hex.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /**
     * Replaces control characters and line/paragraph separators with {@code ?}
     * and bounds length, so untrusted values cannot forge audit log lines.
     */
    static String sanitizeForLog(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(value.length(), MAX_LOG_VALUE_LENGTH));
        for (int i = 0; i < value.length() && sb.length() < MAX_LOG_VALUE_LENGTH; i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                sb.append('?');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /** Trims, removes dashes and whitespace, and uppercases an enrollment code. */
    static String normalizeCode(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '-' || Character.isWhitespace(c)) {
                continue;
            }
            sb.append(c);
        }
        return sb.toString().toUpperCase(Locale.ROOT);
    }

    /** Formats a canonical 32-character code as eight groups of four. */
    static String formatCode(String canonical) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < canonical.length(); i++) {
            if (i > 0 && i % 4 == 0) {
                sb.append('-');
            }
            sb.append(canonical.charAt(i));
        }
        return sb.toString();
    }

    /** 20 SecureRandom bytes encoded as 32 Crockford Base32 characters. */
    private static String generateCode() {
        byte[] bytes = new byte[CODE_BYTES];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder();
        int buffer = 0;
        int bitsLeft = 0;
        for (byte b : bytes) {
            buffer = (buffer << 8) | (b & 0xFF);
            bitsLeft += 8;
            while (bitsLeft >= 5) {
                bitsLeft -= 5;
                sb.append(CROCKFORD[(buffer >> bitsLeft) & 0x1F]);
            }
        }
        if (bitsLeft > 0) {
            sb.append(CROCKFORD[(buffer << (5 - bitsLeft)) & 0x1F]);
        }
        return sb.toString();
    }

    /**
     * Generates and persists a new enrollment code, replacing any previous one.
     *
     * @return {@code {"status":"OK","code":"XXXX-XXXX-...","expiresAt":<millis>}}
     *         or {@code {"status":"ERROR","message":"..."}}. The raw code is
     *         returned here only and is never stored or logged.
     */
    public static JSONObject createEnrollmentCode(String adminId) {
        return createEnrollmentCode(adminId, (String) null);
    }

    /**
     * Generates an enrollment code bound to job/folder scope patterns (comma
     * separated; blank means all jobs). Invalid patterns return BAD_REQUEST.
     */
    public static JSONObject createEnrollmentCode(String adminId, String scopeRaw) {
        java.util.List<String> scopes;
        try {
            scopes = ScopeMatcher.parse(scopeRaw);
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
        return createEnrollmentCodeInternal(adminId, scopes, System.currentTimeMillis(), ENROLLMENT_TTL_MS);
    }

    /** Test-friendly overload accepting the creation time and lifetime. */
    static JSONObject createEnrollmentCode(String adminId, long now, long ttlMs) {
        return createEnrollmentCodeInternal(adminId, java.util.Collections.<String>emptyList(), now, ttlMs);
    }

    static JSONObject createEnrollmentCodeInternal(String adminId, java.util.List<String> scopes,
                                                   long now, long ttlMs) {
        String canonical = generateCode();
        EnrollmentCode code = new EnrollmentCode();
        code.setCodeHash(sha256Hex(canonical));
        code.setCreatedAt(now);
        code.setExpiresAt(now + ttlMs);
        code.setCreatedBy(adminId == null ? "" : adminId);
        code.setConsumedAt(0L);
        code.setScopes(scopes == null ? java.util.Collections.<String>emptyList() : scopes);
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return new JSONObject().element("status", "ERROR").element("message", "plugin not ready");
        }
        synchronized (DEVICE_LOCK) {
            // Hold the store monitor across the read-modify-save-rollback so no
            // concurrent reader or save can observe or persist transient state.
            synchronized (store) {
                EnrollmentCode previous = store.getEnrollmentCode();
                store.setEnrollmentCodeNoSave(code);
                try {
                    store.save();
                } catch (IOException e) {
                    store.setEnrollmentCodeNoSave(previous);
                    LOGGER.warning("Script Sync: failed to persist enrollment code for user="
                            + sanitizeForLog(adminId) + ": " + e.getMessage());
                    return error("failed to persist enrollment code");
                }
            }
        }
        LOGGER.info("Script Sync: user=" + sanitizeForLog(adminId) + " generated an enrollment code expiring at "
                + code.getExpiresAt());
        return new JSONObject().element("status", "OK").element("code", formatCode(canonical))
                .element("expiresAt", code.getExpiresAt())
                .element("scopes", ScopeMatcher.display(code.getScopes()));
    }

    /** Validates a trimmed device name. Returns an error message or null. */
    static String validateDeviceName(String name) {
        if (name == null || name.isEmpty()) {
            return "deviceName is required";
        }
        if (name.length() > MAX_DEVICE_NAME_LENGTH) {
            return "deviceName exceeds " + MAX_DEVICE_NAME_LENGTH + " characters";
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                return "deviceName must not contain control characters or line separators";
            }
        }
        return null;
    }

    private static boolean constantTimeEqualsHex(String a, String b) {
        byte[] left = decodeHex(a);
        byte[] right = decodeHex(b);
        return left != null && right != null && MessageDigest.isEqual(left, right);
    }

    /** 32 SecureRandom bytes as URL-safe Base64 without padding, prefixed pss_. */
    private static String generateToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        RANDOM.nextBytes(bytes);
        return TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * Exchanges a one-time enrollment code for a per-device token. Structurally
     * invalid input returns BAD_REQUEST without consuming the code. An invalid,
     * expired, consumed or mismatching code returns INVALID_CODE with a uniform
     * message.
     */
    public static JSONObject enroll(String rawCode, String rawDeviceName, String remoteAddress) {
        return enroll(rawCode, rawDeviceName, remoteAddress, System.currentTimeMillis());
    }

    /** Package-private overload with an explicit clock for throttle-window tests. */
    static JSONObject enroll(String rawCode, String rawDeviceName, String remoteAddress, long now) {
        String canonical = normalizeCode(rawCode);
        if (!CODE_PATTERN.matcher(canonical).matches()) {
            return badRequest("code must be 32 Crockford Base32 characters separated by dashes");
        }
        String deviceName = rawDeviceName == null ? "" : rawDeviceName.trim();
        String nameError = validateDeviceName(deviceName);
        if (nameError != null) {
            return badRequest(nameError);
        }
        String codeHash = sha256Hex(canonical);
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return error("plugin not ready");
        }
        synchronized (DEVICE_LOCK) {
            pruneFailures(now);
            if (FAILURES.size() >= MAX_ENROLLMENT_FAILURES) {
                long remainingMs = FAILURES.peekFirst() + FAILED_ENROLLMENT_WINDOW_MS - now;
                long retryAfterSeconds = Math.max(1L, Math.min(60L, (remainingMs + 999L) / 1000L));
                return new JSONObject().element("status", "TOO_MANY_ATTEMPTS")
                        .element("message", "too many failed enrollment attempts; try again later")
                        .element("retryAfterSeconds", retryAfterSeconds);
            }
            SyncDevice device;
            String token;
            // Hold the store monitor across the whole read-modify-save-rollback
            // so the device, purged entry and consumedAt become visible and are
            // persisted atomically with respect to other saves and readers.
            synchronized (store) {
                EnrollmentCode stored = store.getEnrollmentCode();
                boolean matches = stored != null
                        && stored.getConsumedAt() == 0
                        && stored.getExpiresAt() > now
                        && constantTimeEqualsHex(codeHash, stored.getCodeHash());
                if (!matches) {
                    FAILURES.addLast(now);
                    pruneFailures(now);
                    return new JSONObject().element("status", "INVALID_CODE")
                            .element("message", "enrollment code is invalid, expired, or already used");
                }
                SyncDevice purged = null;
                if (store.deviceCount() >= MAX_DEVICES) {
                    SyncDevice oldest = store.oldestRevokedDevice();
                    if (oldest == null) {
                        return new JSONObject().element("status", "DEVICE_LIMIT_REACHED")
                                .element("message", "device limit reached (" + MAX_DEVICES
                                        + "); revoke unused devices first");
                    }
                    store.removeDeviceNoSave(oldest.getId());
                    purged = oldest;
                }
                token = generateToken();
                device = new SyncDevice();
                device.setId(java.util.UUID.randomUUID().toString());
                device.setName(deviceName);
                device.setTokenHash(sha256Hex(token));
                device.setCreatedAt(now);
                device.setCreatedBy(stored.getCreatedBy());
                device.setRevoked(false);
                device.setRevokedAt(0L);
                device.setRevokedBy("");
                device.setLastUsedAt(0L);
                device.setScopes(stored.getScopes());
                store.putDeviceNoSave(device);
                long previousConsumedAt = stored.getConsumedAt();
                stored.setConsumedAt(now);
                try {
                    store.save();
                } catch (IOException e) {
                    store.removeDeviceNoSave(device.getId());
                    stored.setConsumedAt(previousConsumedAt);
                    if (purged != null) {
                        store.putDeviceNoSave(purged);
                    }
                    LOGGER.warning("Script Sync: failed to persist enrollment for device="
                            + sanitizeForLog(deviceName) + ": " + e.getMessage());
                    return error("failed to persist enrollment");
                }
                LOGGER.info("Script Sync: device enrolled id=" + device.getId() + " name="
                        + sanitizeForLog(device.getName()) + " createdBy="
                        + sanitizeForLog(stored.getCreatedBy()) + " remote=" + sanitizeForLog(remoteAddress));
            }
            // A successful enrollment clears prior failures so the admin is not
            // left one mistype from lockout.
            FAILURES.clear();
            return new JSONObject().element("status", "ENROLLED")
                    .element("deviceId", device.getId())
                    .element("deviceName", device.getName())
                    .element("token", token)
                    .element("createdAt", device.getCreatedAt())
                    .element("scopes", ScopeMatcher.display(device.getScopes()));
        }
    }

    private static JSONObject badRequest(String message) {
        return new JSONObject().element("status", "BAD_REQUEST").element("message", message);
    }

    private static JSONObject error(String message) {
        return new JSONObject().element("status", "ERROR").element("message", message);
    }

    /**
     * Authenticates a raw device token against active devices. Returns the
     * device actor or null. Updates lastUsedAt in memory and persists it at most
     * once per five minutes per device; a persistence failure is logged and does
     * not reject the request.
     */
    public static SyncActor authenticate(String rawToken) {
        if (rawToken == null) {
            return null;
        }
        String token = rawToken.trim();
        if (token.isEmpty() || token.length() > MAX_TOKEN_HEADER_LENGTH || !token.startsWith(TOKEN_PREFIX)) {
            return null;
        }
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return null;
        }
        String hash = sha256Hex(token);
        synchronized (DEVICE_LOCK) {
            synchronized (store) {
                SyncDevice device = store.findActiveDeviceByTokenHash(hash);
                if (device == null) {
                    return null;
                }
                long now = System.currentTimeMillis();
                store.touchDeviceNoSave(device.getId(), now);
                Long lastPersisted = LAST_USED_PERSISTED.get(device.getId());
                if (lastPersisted == null || now - lastPersisted >= LAST_USED_SAVE_INTERVAL_MS) {
                    try {
                        store.save();
                        // Record the persisted timestamp only on success so a
                        // failed save is retried on a later request, and drop
                        // entries for devices that no longer exist.
                        LAST_USED_PERSISTED.put(device.getId(), now);
                        if (LAST_USED_PERSISTED.size() > store.deviceCount()) {
                            for (String id : LAST_USED_PERSISTED.keySet().toArray(new String[0])) {
                                if (store.findDevice(id) == null) {
                                    LAST_USED_PERSISTED.remove(id);
                                }
                            }
                        }
                    } catch (IOException e) {
                        LOGGER.warning("Script Sync: failed to persist lastUsedAt for device "
                                + device.getId() + ": " + e.getMessage());
                    }
                }
                return SyncActor.device(device.getId(), device.getName(), device.getScopes());
            }
        }
    }

    /** Caller must hold {@link #DEVICE_LOCK}. */
    static boolean isDeviceActiveLocked(String deviceId) {
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return false;
        }
        SyncDevice device = store.findDevice(deviceId);
        return device != null && !device.isRevoked();
    }

    /** Re-checks that a device exists and is not revoked under DEVICE_LOCK. */
    public static boolean isDeviceActive(String deviceId) {
        synchronized (DEVICE_LOCK) {
            return isDeviceActiveLocked(deviceId);
        }
    }

    /**
     * Revokes a device. Idempotent for already-revoked devices (no timestamp
     * change). On persistence failure restores the previous values in memory
     * and writes no audit line.
     */
    public static JSONObject revoke(String deviceId, String adminId) {
        if (deviceId == null || deviceId.trim().isEmpty()) {
            return badRequest("deviceId is required");
        }
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return error("plugin not ready");
        }
        String id = deviceId.trim();
        if (id.length() > MAX_DEVICE_ID_LENGTH) {
            return badRequest("deviceId is invalid");
        }
        synchronized (DEVICE_LOCK) {
            synchronized (store) {
                SyncDevice device = store.findDevice(id);
                if (device == null) {
                    return new JSONObject().element("status", "DEVICE_NOT_FOUND")
                            .element("message", "unknown device id " + id);
                }
                if (device.isRevoked()) {
                    return new JSONObject().element("status", "REVOKED").element("deviceId", id)
                            .element("alreadyRevoked", true);
                }
                long now = System.currentTimeMillis();
                long previousRevokedAt = device.getRevokedAt();
                String previousRevokedBy = device.getRevokedBy();
                device.setRevoked(true);
                device.setRevokedAt(now);
                device.setRevokedBy(adminId == null ? "" : adminId);
                try {
                    store.save();
                } catch (IOException e) {
                    device.setRevoked(false);
                    device.setRevokedAt(previousRevokedAt);
                    device.setRevokedBy(previousRevokedBy);
                    LOGGER.warning("Script Sync: failed to persist revocation for device id="
                            + device.getId() + ": " + e.getMessage());
                    return error("failed to persist revocation");
                }
                LOGGER.info("Script Sync: user=" + sanitizeForLog(adminId) + " revoked device id="
                        + device.getId() + " name=" + sanitizeForLog(device.getName()));
                return new JSONObject().element("status", "REVOKED").element("deviceId", id)
                        .element("alreadyRevoked", false);
            }
        }
    }

    /**
     * Updates the job/folder scope patterns of an existing device. Blank scope
     * means all jobs; invalid patterns return BAD_REQUEST. Persists atomically.
     */
    public static JSONObject updateDeviceScopes(String deviceId, String scopeRaw, String adminId) {
        if (deviceId == null || deviceId.trim().isEmpty()) {
            return badRequest("deviceId is required");
        }
        if (scopeRaw != null && scopeRaw.trim().length() > ScopeMatcher.MAX_SCOPES * ScopeMatcher.MAX_SCOPE_LENGTH) {
            return badRequest("scope input is too long");
        }
        java.util.List<String> scopes;
        try {
            scopes = ScopeMatcher.parse(scopeRaw);
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return error("plugin not ready");
        }
        String id = deviceId.trim();
        synchronized (DEVICE_LOCK) {
            synchronized (store) {
                SyncDevice device = store.findDevice(id);
                if (device == null) {
                    return new JSONObject().element("status", "DEVICE_NOT_FOUND")
                            .element("message", "unknown device id " + id);
                }
                java.util.List<String> previous = device.getScopes() == null
                        ? new java.util.ArrayList<>() : new java.util.ArrayList<>(device.getScopes());
                device.setScopes(scopes);
                try {
                    store.save();
                } catch (IOException e) {
                    device.setScopes(previous);
                    LOGGER.warning("Script Sync: failed to persist scope update for device id="
                            + device.getId() + ": " + e.getMessage());
                    return error("failed to persist device scope");
                }
                LOGGER.info("Script Sync: user=" + sanitizeForLog(adminId) + " updated scopes for device id="
                        + device.getId() + " name=" + sanitizeForLog(device.getName())
                        + " scopes=" + sanitizeForLog(ScopeMatcher.display(device.getScopes())));
                return new JSONObject().element("status", "UPDATED").element("deviceId", id)
                        .element("scopes", ScopeMatcher.display(device.getScopes()));
            }
        }
    }

    /** Thrown when a presented device token is invalid, unknown or revoked. */
    public static final class InvalidTokenException extends Exception {
        private static final long serialVersionUID = 1L;

        InvalidTokenException() {
            super("invalid device token");
        }
    }

    /**
     * Resolves the caller: admin first (session or Basic user plus API token
     * with ADMINISTER), then device via the {@code X-Script-Sync-Token} header.
     *
     * @return the actor, or null when the request carries no usable credentials
     *         so the API can let Jenkins deny it with its own 403 response
     * @throws InvalidTokenException when a token header is present but invalid,
     *         unknown, oversized or revoked
     */
    public static SyncActor resolve(StaplerRequest req) throws InvalidTokenException {
        Jenkins jenkins = Jenkins.get();
        if (jenkins.hasPermission(Jenkins.ADMINISTER)) {
            return SyncActor.admin(SyncService.currentUserId());
        }
        String header = req == null ? null : req.getHeader(TOKEN_HEADER);
        if (header != null && !header.trim().isEmpty()) {
            SyncActor actor = authenticate(header);
            if (actor == null) {
                throw new InvalidTokenException();
            }
            return actor;
        }
        // Non-admin Jenkins users are authorized per item by SyncPermissions.
        org.springframework.security.core.Authentication auth = jenkins.getAuthentication2();
        if (auth != null && !hudson.security.ACL.isAnonymous2(auth)) {
            String name = auth.getName();
            if (name != null && !name.trim().isEmpty()) {
                return SyncActor.user(name);
            }
        }
        return null;
    }
}

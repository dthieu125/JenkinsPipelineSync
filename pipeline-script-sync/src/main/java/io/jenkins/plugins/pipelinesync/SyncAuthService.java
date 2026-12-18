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
import net.sf.json.JSONObject;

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

    /** HTTP header carrying the device token. */
    public static final String TOKEN_HEADER = "X-Script-Sync-Token";
    /** Raw device token prefix. */
    public static final String TOKEN_PREFIX = "pss_";
    /** Canonical 32-character Crockford Base32 code (no I, L, O, U). */
    static final Pattern CODE_PATTERN = Pattern.compile("^[0-9A-HJKMNP-TV-Z]{32}$");

    private static final char[] CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Guards multi-step device and enrollment-code mutations and store saves. */
    static final Object DEVICE_LOCK = new Object();

    private static final Deque<Long> FAILURES = new ArrayDeque<>();
    private static final Map<String, Long> LAST_USED_PERSISTED = new ConcurrentHashMap<>();

    private SyncAuthService() {
    }

    /** Resets in-memory static state; package-private for tests. */
    static void resetForTests() {
        synchronized (DEVICE_LOCK) {
            LAST_USED_PERSISTED.clear();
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
        return createEnrollmentCode(adminId, System.currentTimeMillis(), ENROLLMENT_TTL_MS);
    }

    /** Test-friendly overload accepting the creation time and lifetime. */
    static JSONObject createEnrollmentCode(String adminId, long now, long ttlMs) {
        String canonical = generateCode();
        EnrollmentCode code = new EnrollmentCode();
        code.setCodeHash(sha256Hex(canonical));
        code.setCreatedAt(now);
        code.setExpiresAt(now + ttlMs);
        code.setCreatedBy(adminId == null ? "" : adminId);
        code.setConsumedAt(0L);
        PluginImpl store = PluginImpl.get();
        if (store == null) {
            return new JSONObject().element("status", "ERROR").element("message", "plugin not ready");
        }
        synchronized (DEVICE_LOCK) {
            EnrollmentCode previous = store.getEnrollmentCode();
            store.setEnrollmentCodeNoSave(code);
            try {
                store.save();
            } catch (IOException e) {
                store.setEnrollmentCodeNoSave(previous);
                return new JSONObject().element("status", "ERROR")
                        .element("message", "failed to persist enrollment code: " + e.getMessage());
            }
        }
        LOGGER.info(() -> "Script Sync: user=" + adminId + " generated an enrollment code expiring at "
                + code.getExpiresAt());
        return new JSONObject().element("status", "OK").element("code", formatCode(canonical))
                .element("expiresAt", code.getExpiresAt());
    }
}

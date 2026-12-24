package io.jenkins.plugins.pipelinesync;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Job/folder scope matching for device tokens and enrollment codes.
 *
 * <p>An empty scope list (or a single {@code *} pattern) means all jobs,
 * preserving the legacy 2.0.0/2.1.0 device behavior. Supported patterns:</p>
 * <ul>
 *   <li>{@code folder} — exact job name or any descendant of the folder</li>
 *   <li>{@code folder/*} — direct children of the folder</li>
 *   <li>{@code folder/**} — any descendant of the folder</li>
 *   <li>glob patterns with {@code *} (one path segment), {@code **} (any segments) and {@code ?}</li>
 * </ul>
 */
public final class ScopeMatcher {

    public static final int MAX_SCOPE_LENGTH = 256;
    public static final int MAX_SCOPES = 64;

    private ScopeMatcher() {
    }

    /** Normalizes a comma/semicolon separated scope string. Blank input means all jobs (empty list). */
    public static List<String> parse(String raw) {
        if (raw == null) {
            return Collections.emptyList();
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                throw new IllegalArgumentException("scope must not contain control characters");
            }
        }
        List<String> tokens = new ArrayList<>();
        for (String token : raw.split("[,;]+")) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty()) {
                tokens.add(trimmed);
            }
        }
        return normalize(tokens);
    }

    /** Validates and de-duplicates explicit patterns; throws IllegalArgumentException on bad input. */
    public static List<String> normalize(Collection<String> raw) {
        if (raw == null) {
            return Collections.emptyList();
        }
        Set<String> deduped = new LinkedHashSet<>();
        for (String entry : raw) {
            if (entry == null) {
                continue;
            }
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            validatePattern(trimmed);
            deduped.add(trimmed);
        }
        if (deduped.size() > MAX_SCOPES) {
            throw new IllegalArgumentException("at most " + MAX_SCOPES + " scopes are allowed");
        }
        return new ArrayList<>(deduped);
    }

    private static void validatePattern(String pattern) {
        if (pattern.length() > MAX_SCOPE_LENGTH) {
            throw new IllegalArgumentException("scope pattern exceeds " + MAX_SCOPE_LENGTH + " characters");
        }
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                throw new IllegalArgumentException("scope pattern must not contain control characters");
            }
            if (c == '\\') {
                throw new IllegalArgumentException("scope pattern must use '/' separators");
            }
        }
        if (pattern.startsWith("/") || pattern.contains("//")) {
            throw new IllegalArgumentException("scope pattern must be relative without empty segments");
        }
    }

    /** True when the scope list applies to every job (blank or contains {@code *}). */
    public static boolean isRestricted(Collection<String> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return false;
        }
        for (String scope : scopes) {
            if (scope != null && "*".equals(scope.trim())) {
                return false;
            }
        }
        return true;
    }

    public static boolean allows(Collection<String> scopes, String jobFullName) {
        if (jobFullName == null || jobFullName.trim().isEmpty()) {
            return false;
        }
        if (!isRestricted(scopes)) {
            return true;
        }
        String job = jobFullName.trim();
        for (String raw : scopes) {
            if (raw == null) {
                continue;
            }
            String pattern = raw.trim();
            while (pattern.endsWith("/") && pattern.length() > 1) {
                pattern = pattern.substring(0, pattern.length() - 1);
            }
            if (pattern.isEmpty()) {
                continue;
            }
            if ("*".equals(pattern)) {
                return true;
            }
            if (pattern.equals(job)) {
                return true;
            }
            if (pattern.endsWith("/**")) {
                String base = pattern.substring(0, pattern.length() - 3);
                if (base.isEmpty() || job.startsWith(base + "/")) {
                    return true;
                }
                continue;
            }
            if (pattern.endsWith("/*")) {
                String base = pattern.substring(0, pattern.length() - 2);
                if (base.isEmpty()) {
                    return !job.contains("/");
                }
                if (job.startsWith(base + "/")) {
                    String rest = job.substring(base.length() + 1);
                    if (!rest.isEmpty() && !rest.contains("/")) {
                        return true;
                    }
                }
                continue;
            }
            if (pattern.indexOf('*') >= 0 || pattern.indexOf('?') >= 0) {
                if (glob(pattern).matcher(job).matches()) {
                    return true;
                }
                // A glob matching a folder also covers its descendants.
                if (glob(pattern + "/**").matcher(job).matches()) {
                    return true;
                }
                continue;
            }
            // Plain folder/job name: exact match or descendant of the folder.
            if (job.startsWith(pattern + "/")) {
                return true;
            }
        }
        return false;
    }

    private static Pattern glob(String pattern) {
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                if (i + 1 < pattern.length() && pattern.charAt(i + 1) == '*') {
                    regex.append(".*");
                    i++;
                } else {
                    regex.append("[^/]*");
                }
            } else if (c == '?') {
                regex.append("[^/]");
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        regex.append("$");
        return Pattern.compile(regex.toString());
    }

    /** Human-readable scope summary for UI/API output. */
    public static String display(Collection<String> scopes) {
        if (!isRestricted(scopes)) {
            return "*";
        }
        List<String> parts = new ArrayList<>();
        for (String s : scopes) {
            if (s != null && !s.trim().isEmpty()) {
                parts.add(s.trim());
            }
        }
        return String.join(", ", parts);
    }

    /** Comma-separated editable form value; blank for unrestricted legacy devices. */
    public static String toEditableString(Collection<String> scopes) {
        if (scopes == null || scopes.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (String s : scopes) {
            if (s != null && !s.trim().isEmpty() && !"*".equals(s.trim())) {
                parts.add(s.trim());
            }
        }
        return String.join(", ", parts);
    }

}

package com.vr.portfolioplanner.client;

import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Redacts secrets from anything that is about to be logged or written to a report: request payloads,
 * header maps and response bodies. Keys are matched case-insensitively; JWTs and
 * {@code Basic}/{@code Bearer} values are redacted wherever they appear, even under an unexpected key.
 */
public final class LogSanitizer {

    static final String REDACTED = "***REDACTED***";

    private static final String SECRET_KEYS =
        "password|passwd|pwd|token|access_token|refresh_token|auth[-_]?token|authorization|cookie|set-cookie"
        + "|json[-_]?api[-_]?key|api[-_]?key|secret|jwt|session(?:id)?";

    /** {@code "key": "value"} (JSON string values) */
    private static final Pattern JSON_PAIR = Pattern.compile(
        "(?i)(\"(?:" + SECRET_KEYS + ")\"\\s*:\\s*)\"[^\"]*\"");
    /** {@code key=value} (form-field / header lines) */
    private static final Pattern KV_LINE = Pattern.compile(
        "(?im)^(\\s*(?:" + SECRET_KEYS + ")\\s*[=:]\\s*).*$");
    private static final Pattern JWT = Pattern.compile("eyJ[\\w-]{5,}\\.[\\w-]{5,}\\.[\\w-]*");
    private static final Pattern SCHEME_VALUE = Pattern.compile("(?i)\\b(Basic|Bearer)\\s+[A-Za-z0-9._~+/=-]{8,}");

    private LogSanitizer() {}

    /** Redacts secrets in free text (JSON bodies, form-field dumps, error messages). */
    public static String redact(String text) {
        if (text == null) return "";
        String out = JSON_PAIR.matcher(text).replaceAll("$1\"" + REDACTED + "\"");
        out = KV_LINE.matcher(out).replaceAll("$1" + REDACTED);
        out = JWT.matcher(out).replaceAll(REDACTED);
        out = SCHEME_VALUE.matcher(out).replaceAll("$1 " + REDACTED);
        return out;
    }

    /** Redacts, collapses whitespace and cuts to {@code maxChars} (marking the cut). */
    public static String bounded(String text, int maxChars) {
        String s = redact(text).replaceAll("\\s+", " ").trim();
        return s.length() <= maxChars ? s : s.substring(0, maxChars) + "…[truncated, " + s.length() + " chars]";
    }

    /** Header names with values replaced: only the credential-bearing headers are masked. */
    public static String headers(Map<String, String> headers) {
        if (headers == null) return "{}";
        return headers.entrySet().stream()
            .map(e -> e.getKey() + "=" + (isSecretName(e.getKey()) ? REDACTED : e.getValue()))
            .collect(Collectors.joining(", ", "{", "}"));
    }

    static boolean isSecretName(String name) {
        return name != null && Pattern.compile("(?i)^(?:" + SECRET_KEYS + ")$").matcher(name).matches();
    }
}

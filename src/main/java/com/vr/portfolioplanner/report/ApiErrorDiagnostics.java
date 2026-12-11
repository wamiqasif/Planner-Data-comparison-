package com.vr.portfolioplanner.report;

import com.vr.portfolioplanner.client.ApiResponse;
import com.vr.portfolioplanner.client.LogSanitizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Collects one diagnostic row per non-2xx / transport-failed API call and writes them to a CSV so a
 * 5xx can be reproduced and handed to the backend team: test-case id, API, endpoint, sanitized
 * payload, status, duration, correlation id and a bounded, sanitized body. Authentication failures
 * (401/403), server errors (5xx) and transport errors are labelled separately.
 *
 * <p>Nothing here ever holds a secret: payloads and bodies pass through {@link LogSanitizer}.
 */
public final class ApiErrorDiagnostics {

    private static final Logger log = LoggerFactory.getLogger(ApiErrorDiagnostics.class);
    private static final int BODY_LIMIT = 500;
    private static final int PAYLOAD_LIMIT = 1000;
    private static final List<String> ROWS = new CopyOnWriteArrayList<>();

    static final String HEADER =
        "TestCaseID,API,Failure_Class,Endpoint,HTTP_Status,Duration_ms,Correlation_Id,Request_Timestamp,Sanitized_Payload,Sanitized_Body";

    private ApiErrorDiagnostics() {}

    /** Failure class of a response: {@code null} when the call succeeded (2xx) or was an ordinary 4xx. */
    public static String classify(ApiResponse r) {
        if (r == null) return null;
        if (r.isNetworkError()) return r.getErrorMessage() != null && r.getErrorMessage().toLowerCase().contains("timeout")
            ? "TIMEOUT" : "TRANSPORT_ERROR";
        int s = r.getStatusCode();
        if (s == 401 || s == 403) return "AUTHENTICATION_FAILURE";
        if (s >= 500) return "SERVER_ERROR";
        return null;
    }

    /** Records {@code response} if it is an execution failure; no-op for successful/normal responses. */
    public static void record(String testCaseId, String endpoint, String payload, ApiResponse response) {
        String cls = classify(response);
        if (cls == null) return;
        ROWS.add(String.join(",",
            csv(testCaseId), csv(response.getApiLabel()), csv(cls), csv(endpoint),
            String.valueOf(response.getStatusCode()), String.valueOf(response.getResponseTimeMs()),
            csv(response.getCorrelationId()),
            csv(String.valueOf(response.getRequestTimestamp())),
            csv(LogSanitizer.bounded(payload, PAYLOAD_LIMIT)),
            csv(response.isNetworkError()
                ? LogSanitizer.bounded(response.getErrorMessage(), BODY_LIMIT)
                : LogSanitizer.bounded(response.getResponseBody(), BODY_LIMIT))));
    }

    public static int size() { return ROWS.size(); }

    public static void clear() { ROWS.clear(); }

    /** Writes the CSV; does nothing when there were no execution failures. */
    public static void write(Path file) {
        if (ROWS.isEmpty()) return;
        try {
            Files.createDirectories(file.getParent());
            try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                w.write(HEADER);
                w.write("\n");
                for (String row : ROWS) { w.write(row); w.write("\n"); }
            }
            log.info("API execution-error diagnostics written: {} ({} row(s))", file.toAbsolutePath(), ROWS.size());
        } catch (IOException e) {
            log.error("Could not write API diagnostics: {}", e.getMessage());
        }
    }

    static String csv(String v) {
        String s = v == null ? "" : v;
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }
}

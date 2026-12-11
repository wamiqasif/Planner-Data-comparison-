package com.vr.portfolioplanner.payload;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An Excel row cannot be turned into a valid request (a required field is blank/zero/non-numeric).
 * Distinct from a framework bug: the row is reported {@code INVALID_TEST_DATA} and neither API is called,
 * so malformed input is never sent as if it were a valid business case and no default is invented.
 */
public class InvalidTestDataException extends IllegalArgumentException {

    private static final Pattern QUOTED_FIELD = Pattern.compile("'([A-Za-z0-9_]+)'");
    private static final Pattern LEADING_FIELD = Pattern.compile("\\b([a-z][a-z0-9_]*) must be");

    private final String field;

    public InvalidTestDataException(String message) {
        super(message);
        this.field = extractField(message);
    }

    public InvalidTestDataException(String field, String message) {
        super(message);
        this.field = field;
    }

    /** The Excel/payload field that is invalid, or "(unknown)". */
    public String getField() { return field; }

    static String extractField(String message) {
        if (message == null) return "(unknown)";
        Matcher q = QUOTED_FIELD.matcher(message);
        if (q.find()) return q.group(1);
        Matcher l = LEADING_FIELD.matcher(message);
        if (l.find()) return l.group(1);
        return "(unknown)";
    }
}

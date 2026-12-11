package com.vr.portfolioplanner.report;

import com.vr.portfolioplanner.compare.Mismatch;
import com.vr.portfolioplanner.compare.MismatchType;

import java.util.Collection;
import java.util.EnumSet;
import java.util.Set;

/**
 * Root-cause classification of one test case. Mismatches describe <em>what</em> differed; this says
 * <em>why the row did not pass</em>, so framework defects, bad test data, backend failures and
 * genuine business differences are never counted under the same heading.
 *
 * <p>Each failing row has exactly one {@linkplain #classify primary} cause (priority order = the
 * declaration order below) and the full set of causes present ({@link #allOf}), so a row with an
 * ambiguous pairing <em>and</em> an amount difference is visible under both.
 */
public enum RootCause {

    /** Row passed. */
    NONE,

    /** The framework itself threw (unexpected exception). Never a statement about the APIs. */
    FRAMEWORK_ERROR,

    /** The Excel row is missing/invalid input; no API call was made. */
    INVALID_TEST_DATA,

    /** An API returned 5xx / auth failure / no response, or its body could not be read. */
    API_EXECUTION_ERROR,

    /** Business rule could not be evaluated because required data/configuration is unavailable. */
    REQUIRED_DATA_NOT_AVAILABLE,

    /** Funds could not be paired one-to-one (duplicate category, duplicate plan_id). */
    PAIRING_AMBIGUOUS,

    /** An API-1 alternate fund was paired but failed a business rule. */
    ALTERNATE_FUND_REJECTED,

    /** Amounts/fields/counts/missing/extra funds differ between the two APIs. */
    BUSINESS_VALUE_MISMATCH;

    /** The single highest-priority cause for a row. */
    public static RootCause classify(String executionStatus, Collection<Mismatch> mismatches) {
        if ("PASS".equals(executionStatus)) return NONE;
        if ("INVALID_TEST_DATA".equals(executionStatus)) return INVALID_TEST_DATA;
        if ("ERROR".equals(executionStatus)) return FRAMEWORK_ERROR;
        Set<RootCause> all = allOf(executionStatus, mismatches);
        for (RootCause c : values()) {
            if (c != NONE && all.contains(c)) return c;
        }
        return NONE;
    }

    /** Every cause present on the row (failing mismatches only). */
    public static Set<RootCause> allOf(String executionStatus, Collection<Mismatch> mismatches) {
        Set<RootCause> causes = EnumSet.noneOf(RootCause.class);
        if ("INVALID_TEST_DATA".equals(executionStatus)) causes.add(INVALID_TEST_DATA);
        if ("ERROR".equals(executionStatus)) causes.add(FRAMEWORK_ERROR);
        if (mismatches != null) {
            for (Mismatch m : mismatches) {
                if (!m.isFailing()) continue;
                causes.add(of(m.getMismatchType()));
            }
        }
        return causes;
    }

    static RootCause of(MismatchType t) {
        return switch (t) {
            case API_EXECUTION_ERROR                -> API_EXECUTION_ERROR;
            case ALTERNATE_FUND_DATA_UNAVAILABLE    -> REQUIRED_DATA_NOT_AVAILABLE;
            case ALTERNATE_FUND_PAIRING_AMBIGUOUS,
                 DUPLICATE_PLAN_ID                  -> PAIRING_AMBIGUOUS;
            case ALTERNATE_FUND_REJECTED            -> ALTERNATE_FUND_REJECTED;
            default                                 -> BUSINESS_VALUE_MISMATCH;
        };
    }
}

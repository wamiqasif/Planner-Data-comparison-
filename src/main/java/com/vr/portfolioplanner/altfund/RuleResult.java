package com.vr.portfolioplanner.altfund;

import java.util.Objects;

/** Immutable outcome + human-readable reason for one alternate-fund business rule. */
public final class RuleResult {

    private final RuleOutcome outcome;
    private final String      reason;
    /** For {@link RuleOutcome#REQUIRED_DATA_NOT_AVAILABLE} only: the exact field/config value that is missing. */
    private final String      missingField;

    private RuleResult(RuleOutcome outcome, String reason, String missingField) {
        this.outcome      = Objects.requireNonNull(outcome, "outcome");
        this.reason       = reason;
        this.missingField = missingField;
    }

    public static RuleResult pass(String reason)           { return new RuleResult(RuleOutcome.PASS, reason, null); }
    public static RuleResult fail(String reason)            { return new RuleResult(RuleOutcome.FAIL, reason, null); }
    public static RuleResult notApplicable(String reason)   { return new RuleResult(RuleOutcome.NOT_APPLICABLE, reason, null); }
    public static RuleResult dataUnavailable(String reason) { return new RuleResult(RuleOutcome.REQUIRED_DATA_NOT_AVAILABLE, reason, null); }
    public static RuleResult dataUnavailable(String reason, String missingField) {
        return new RuleResult(RuleOutcome.REQUIRED_DATA_NOT_AVAILABLE, reason, missingField);
    }

    public RuleOutcome getOutcome() { return outcome; }
    public String       getReason() { return reason; }
    public String       getMissingField() { return missingField; }

    @Override
    public String toString() {
        return reason != null ? outcome + " (" + reason + ")" : outcome.toString();
    }
}

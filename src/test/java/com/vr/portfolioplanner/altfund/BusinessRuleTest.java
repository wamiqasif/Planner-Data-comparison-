package com.vr.portfolioplanner.altfund;

import com.vr.portfolioplanner.response.model.FundEntry;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Set;

/**
 * The five alternate-fund business rules, each with its exception, its missing-data case and
 * combinations. The rule reference values (prohibited / not-rated categories, WATCHLISTED tag) are
 * illustrative test values passed through {@link FundClassificationRules.Config}; production values
 * stay unconfigured and are never guessed.
 */
public class BusinessRuleTest {

    private static final FundClassificationRules.Config CFG = new FundClassificationRules.Config(
        Set.of("Other: ETF"), Set.of("Debt: Liquid"), "WATCHLISTED");
    private static final FundClassificationRules.Config UNCONFIGURED = FundClassificationRules.Config.DEFAULT;

    // ---------------------------------------------------------------- Rule 1
    @Test(groups = "compare", description = "Rule 1: Good (opinion_type_id=1) passes")
    public void rule1_good_passes() {
        Assert.assertEquals(eval(op(1, false, 4, null), "Equity: Mid Cap").getRule1().getOutcome(), RuleOutcome.PASS);
    }

    @Test(groups = "compare", description = "Rule 1: Analyst's Choice passes")
    public void rule1_analystChoice_passes() {
        Assert.assertEquals(eval(op(1, true, 5, null), "Equity: Mid Cap").getRule1().getOutcome(), RuleOutcome.PASS);
    }

    @Test(groups = "compare", description = "Rule 1: any other opinion fails; absent from fund-opinion-data fails")
    public void rule1_otherOpinion_fails() {
        Assert.assertEquals(eval(op(2, false, 4, null), "Equity: Mid Cap").getRule1().getOutcome(), RuleOutcome.FAIL);
        Assert.assertEquals(eval(FundOpinionSnapshot.notFound("ALT"), "Equity: Mid Cap").getRule1().getOutcome(), RuleOutcome.FAIL);
    }

    @Test(groups = "compare", description = "Rule 1: opinion fetch failure / missing opinion_type_id → data unavailable naming the field")
    public void rule1_missingData() {
        AlternateFundAudit a = evalWith(op(null, false, 4, null), "x", "Equity: Mid Cap", "Equity: Mid Cap", CFG, null);
        Assert.assertEquals(a.getRule1().getOutcome(), RuleOutcome.REQUIRED_DATA_NOT_AVAILABLE);
        Assert.assertEquals(a.getRule1().getMissingField(), "opinion_type_id");
        AlternateFundAudit b = evalWith(op(1, false, 4, null), "x", "Equity: Mid Cap", "Equity: Mid Cap", CFG, "HTTP 500");
        Assert.assertEquals(b.getRule1().getOutcome(), RuleOutcome.REQUIRED_DATA_NOT_AVAILABLE);
    }

    // ---------------------------------------------------------------- Rule 2
    @Test(groups = "compare", description = "Rule 2: prohibited category fails, other category passes")
    public void rule2_prohibited() {
        Assert.assertEquals(eval(op(1, false, 4, null), "Other: ETF").getRule2().getOutcome(), RuleOutcome.FAIL);
        Assert.assertEquals(eval(op(1, false, 4, null), "Equity: Mid Cap").getRule2().getOutcome(), RuleOutcome.PASS);
    }

    @Test(groups = "compare", description = "Rule 2: an unconfigured prohibited list passes but says so explicitly")
    public void rule2_unconfiguredList_isFlagged() {
        AlternateFundAudit a = evalWith(op(1, false, 4, null), "x", "Equity: Mid Cap", "Equity: Mid Cap", UNCONFIGURED, null);
        Assert.assertEquals(a.getRule2().getOutcome(), RuleOutcome.PASS);
        Assert.assertTrue(a.getRule2().getReason().contains("not effectively enforced"), a.getRule2().getReason());
    }

    @Test(groups = "compare", description = "Rule 2: missing category_name → data unavailable")
    public void rule2_missingCategory() {
        AlternateFundAudit a = evalWith(op(1, false, 4, null), "x", null, "Equity: Mid Cap", CFG, null);
        Assert.assertEquals(a.getRule2().getOutcome(), RuleOutcome.REQUIRED_DATA_NOT_AVAILABLE);
        Assert.assertEquals(a.getRule2().getMissingField(), "category_name");
    }

    // ---------------------------------------------------------------- Rule 3
    @Test(groups = "compare", description = "Rule 3: original NOT an index fund → NOT_APPLICABLE, and that alone never rejects")
    public void rule3_notApplicable_doesNotReject() {
        AlternateFundAudit a = evalWith(op(1, false, 4, null), "Fund Direct-G", "Equity: Mid Cap", "Equity: Large Cap", CFG, null);
        Assert.assertEquals(a.getRule3().getOutcome(), RuleOutcome.NOT_APPLICABLE);
        Assert.assertEquals(a.getFinalResult(), "PASS");
    }

    @Test(groups = "compare", description = "Rule 3: index original replaced by index passes; by non-index fails")
    public void rule3_indexReplacement() {
        Assert.assertEquals(evalWith(op(1, false, 4, null), "Nifty Index", "Other: Index Funds", "Other: Index Funds", CFG, null)
            .getRule3().getOutcome(), RuleOutcome.PASS);
        Assert.assertEquals(evalWith(op(1, false, 4, null), "Nifty Index", "Equity: Large Cap", "Other: Index Funds", CFG, null)
            .getRule3().getOutcome(), RuleOutcome.FAIL);
    }

    @Test(groups = "compare", description = "Rule 3: original NAMED an index fund but its SEBI category doesn't say so → "
            + "data unavailable (NOT_APPLICABLE would be a guess), never a silent pass")
    public void rule3_indexByNameOnly_isAGap() {
        AlternateFundAudit a = evalWith(op(1, false, 4, null), "UTI Nifty 50 Index Direct-G", "Equity: Large Cap", "Equity: Large Cap", CFG, null);
        Assert.assertEquals(a.getRule3().getOutcome(), RuleOutcome.REQUIRED_DATA_NOT_AVAILABLE);
        Assert.assertEquals(a.getMatchType(), MatchType.REQUIRED_DATA_NOT_AVAILABLE);
        Assert.assertFalse(a.getGapField().isBlank());
    }

    // ---------------------------------------------------------------- Rule 4
    @Test(groups = "compare", description = "Rule 4: Good, not Analyst's Choice, 1-3 star fails; 4-5 star passes")
    public void rule4_lowRating() {
        Assert.assertEquals(eval(op(1, false, 3, null), "Equity: Mid Cap").getRule4().getOutcome(), RuleOutcome.FAIL);
        Assert.assertEquals(eval(op(1, false, 1, null), "Equity: Mid Cap").getRule4().getOutcome(), RuleOutcome.FAIL);
        Assert.assertEquals(eval(op(1, false, 4, null), "Equity: Mid Cap").getRule4().getOutcome(), RuleOutcome.PASS);
    }

    @Test(groups = "compare", description = "Rule 4: an Analyst's Choice fund is exempt regardless of stars")
    public void rule4_analystChoiceExempt() {
        Assert.assertEquals(eval(op(1, true, 2, null), "Equity: Mid Cap").getRule4().getOutcome(), RuleOutcome.PASS);
    }

    @Test(groups = "compare", description = "Rule 4: the not-rated-category exception makes the rule NOT_APPLICABLE (no rejection)")
    public void rule4_notRatedCategoryException() {
        AlternateFundAudit a = eval(op(1, false, 2, null), "Debt: Liquid");
        Assert.assertEquals(a.getRule4().getOutcome(), RuleOutcome.NOT_APPLICABLE);
        Assert.assertNotEquals(a.getMatchType(), MatchType.ALTERNATE_REJECTED);
    }

    @Test(groups = "compare", description = "Rule 4: null rating with no exception configured → data unavailable naming the missing config")
    public void rule4_nullRating_isAGap() {
        AlternateFundAudit a = eval(op(1, false, null, null), "Equity: Mid Cap");
        Assert.assertEquals(a.getRule4().getOutcome(), RuleOutcome.REQUIRED_DATA_NOT_AVAILABLE);
        Assert.assertTrue(a.getRule4().getMissingField().contains("NOT_RATED_CATEGORY_NAMES"));
    }

    @Test(groups = "compare", description = "Rule 4: not applicable unless the fund is a Good-opinion fund")
    public void rule4_notGood_notApplicable() {
        Assert.assertEquals(eval(op(2, false, 2, null), "Equity: Mid Cap").getRule4().getOutcome(), RuleOutcome.NOT_APPLICABLE);
    }

    // ---------------------------------------------------------------- Rule 5
    @Test(groups = "compare", description = "Rule 5: Analyst's Choice tagged WATCHLISTED is rejected")
    public void rule5_watchlisted_rejected() {
        AlternateFundAudit a = eval(op(1, true, 5, "WATCHLISTED"), "Equity: Mid Cap");
        Assert.assertEquals(a.getRule5().getOutcome(), RuleOutcome.FAIL);
        Assert.assertEquals(a.getMatchType(), MatchType.ALTERNATE_REJECTED);
    }

    @Test(groups = "compare", description = "Rule 5: tag_name null = not watchlisted; blank tag = no tag; other tag passes")
    public void rule5_nullBlankAndOtherTags_pass() {
        Assert.assertEquals(eval(op(1, true, 5, null), "Equity: Mid Cap").getRule5().getOutcome(), RuleOutcome.PASS);
        Assert.assertEquals(eval(op(1, true, 5, ""), "Equity: Mid Cap").getRule5().getOutcome(), RuleOutcome.PASS);
        Assert.assertEquals(eval(op(1, true, 5, "  "), "Equity: Mid Cap").getRule5().getOutcome(), RuleOutcome.PASS);
        Assert.assertEquals(eval(op(1, true, 5, "NEW"), "Equity: Mid Cap").getRule5().getOutcome(), RuleOutcome.PASS);
    }

    @Test(groups = "compare", description = "Rule 5: a non-blank tag with no configured WATCHLISTED value is REQUIRED_DATA_NOT_AVAILABLE, not a guess")
    public void rule5_tagPresentButWatchlistValueUnconfigured() {
        AlternateFundAudit a = evalWith(op(1, true, 5, "SOMETAG"), "x", "Equity: Mid Cap", "Equity: Mid Cap", UNCONFIGURED, null);
        Assert.assertEquals(a.getRule5().getOutcome(), RuleOutcome.REQUIRED_DATA_NOT_AVAILABLE);
        Assert.assertTrue(a.getRule5().getMissingField().contains("WATCHLIST_TAG_VALUE"));
        Assert.assertEquals(a.getGapField().contains("WATCHLIST_TAG_VALUE"), true);
        Assert.assertEquals(a.getGapRule(), "Rule 5 - Analyst's Choice+Watchlisted");
    }

    @Test(groups = "compare", description = "Rule 5: not an Analyst's Choice fund → NOT_APPLICABLE even if tagged")
    public void rule5_notAnalystChoice_notApplicable() {
        Assert.assertEquals(eval(op(1, false, 4, "WATCHLISTED"), "Equity: Mid Cap").getRule5().getOutcome(), RuleOutcome.NOT_APPLICABLE);
    }

    // ---------------------------------------------------------------- combined
    @Test(groups = "compare", description = "Combined: several failing rules are all reported in the failed condition")
    public void combined_multipleFailures() {
        AlternateFundAudit a = eval(op(2, false, 2, null), "Other: ETF");
        Assert.assertEquals(a.getMatchType(), MatchType.ALTERNATE_REJECTED);
        Assert.assertTrue(a.getFailedCondition().contains("Rule 1") && a.getFailedCondition().contains("Rule 2"), a.getFailedCondition());
    }

    @Test(groups = "compare", description = "Combined: a definite FAIL outranks an unresolved gap (fund is rejected, not 'unknown')")
    public void combined_failBeatsGap() {
        AlternateFundAudit a = evalWith(op(2, true, 5, "SOMETAG"), "x", "Equity: Mid Cap", "Equity: Mid Cap", UNCONFIGURED, null);
        // Rule 1 passes via Analyst's Choice here, so make Rule 2 fail through CFG while Rule 5 stays a gap
        AlternateFundAudit b = evalWith(op(1, true, 5, "SOMETAG"), "x", "Other: ETF", "Equity: Mid Cap",
            new FundClassificationRules.Config(Set.of("Other: ETF"), Set.of(), null), null);
        Assert.assertEquals(b.getRule2().getOutcome(), RuleOutcome.FAIL);
        Assert.assertEquals(b.getRule5().getOutcome(), RuleOutcome.REQUIRED_DATA_NOT_AVAILABLE);
        Assert.assertEquals(b.getMatchType(), MatchType.ALTERNATE_REJECTED);
        Assert.assertNotNull(a);
    }

    @Test(groups = "compare", description = "Combined: all rules pass or are not applicable → ALTERNATE_MATCH")
    public void combined_allPass() {
        AlternateFundAudit a = eval(op(1, false, 5, null), "Equity: Mid Cap");
        Assert.assertEquals(a.getMatchType(), MatchType.ALTERNATE_MATCH);
        Assert.assertEquals(a.getFinalResult(), "PASS");
    }

    // ---------------------------------------------------------------- helpers
    private static FundOpinionSnapshot op(Integer type, Boolean pick, Integer rating, String tag) {
        return FundOpinionSnapshot.found("ALT", type, pick, rating, tag);
    }

    private static AlternateFundAudit eval(FundOpinionSnapshot opinion, String altCategory) {
        return evalWith(opinion, "Original Fund Direct-G", altCategory, altCategory, CFG, null);
    }

    private static AlternateFundAudit evalWith(FundOpinionSnapshot opinion, String origName, String altCategory,
                                               String origCategory, FundClassificationRules.Config cfg, String fetchError) {
        FundEntry orig = FundEntry.builder().planId("ORIG").planName(origName).categoryId("c").categoryFmt("c")
            .amount(BigDecimal.TEN).legs(new ArrayList<>()).build();
        FundEntry alt = FundEntry.builder().planId("ALT").planName("Alt Fund Direct-G").categoryId("c").categoryFmt("c")
            .amount(BigDecimal.TEN).legs(new ArrayList<>()).build();
        return AlternateFundValidator.evaluateAlternate("TC", orig, alt, opinion, fetchError,
            FundDetailsSnapshot.found("ALT", altCategory), FundDetailsSnapshot.found("ORIG", origCategory),
            AlternateFundValidator.PairingMethod.CATEGORY, cfg);
    }
}

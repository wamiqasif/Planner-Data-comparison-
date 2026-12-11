package com.vr.portfolioplanner.compare;

import com.vr.portfolioplanner.altfund.AlternateFundAudit;
import com.vr.portfolioplanner.altfund.AlternateFundValidator;
import com.vr.portfolioplanner.altfund.FundDetailsClient;
import com.vr.portfolioplanner.altfund.FundDetailsSnapshot;
import com.vr.portfolioplanner.altfund.FundOpinionClient;
import com.vr.portfolioplanner.altfund.FundOpinionSnapshot;
import com.vr.portfolioplanner.altfund.MatchType;
import com.vr.portfolioplanner.altfund.PairingStrategy;
import com.vr.portfolioplanner.report.RootCause;
import com.vr.portfolioplanner.response.model.BreakdownEntry;
import com.vr.portfolioplanner.response.model.ExtractedResponse;
import com.vr.portfolioplanner.response.model.FundEntry;
import org.testng.Assert;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Regression suite for the pairing sequence: exact plan_id → unique category_name → serial fallback
 * (duplicate-category groups only) → classify what is genuinely unpaired. API-2 is the original,
 * API-1 the alternate. Live Fund Details / Fund Opinion calls are replaced by primed snapshots.
 */
public class AlternatePairingRegressionTest {

    private static final String TC = "TC_PAIRING";

    private final Map<String, FundDetailsSnapshot> details = new HashMap<>();
    private final Map<String, FundOpinionSnapshot> opinions = new HashMap<>();

    @BeforeMethod(alwaysRun = true)
    public void reset() {
        details.clear();
        opinions.clear();
        AlternateFundValidator.setCrossCategorySerialFallbackForTest(null); // strict default
    }

    @AfterMethod(alwaysRun = true)
    public void cleanUp() {
        FundDetailsClient.resetForTest();
        FundOpinionClient.resetForTest();
        AlternateFundValidator.setCrossCategorySerialFallbackForTest(null);
    }

    // ------------------------------------------------------------------ exact

    @Test(groups = "compare", description = "Exact plan_id matches need no alternate logic and PASS")
    public void exactMatches_noPairingNeeded() {
        ComparisonResult r = run(List.of(f("P1", "Cat1"), f("P2", "Cat2")), List.of(f("P1", "Cat1"), f("P2", "Cat2")));
        Assert.assertTrue(r.isPassed(), r.getFailingMismatches().toString());
        Assert.assertTrue(r.getAlternateFundAudits().isEmpty());
    }

    // --------------------------------------------------------- unique category

    @Test(groups = "compare", description = "A category held by exactly one orphan per side is a CATEGORY_MATCH; "
            + "both plan IDs and the strategy are recorded and an exact match elsewhere is untouched")
    public void uniqueCategoryMatch_recordsStrategyAndBothPlanIds() {
        details("ALT", "Liquid"); details("ORIG", "Liquid");
        good("ALT");
        ComparisonResult r = run(List.of(f("P1", "Cat1"), f("ALT", "Liquid")), List.of(f("P1", "Cat1"), f("ORIG", "Liquid")));

        Assert.assertEquals(r.getAlternateFundAudits().size(), 1);
        AlternateFundAudit a = r.getAlternateFundAudits().get(0);
        Assert.assertEquals(a.getMatchType(), MatchType.ALTERNATE_MATCH);
        Assert.assertEquals(a.getPairingStrategy(), PairingStrategy.CATEGORY_MATCH);
        Assert.assertEquals(a.getApi1PlanId(), "ALT");
        Assert.assertEquals(a.getApi2PlanId(), "ORIG");
        Assert.assertTrue(r.isPassed(), r.getFailingMismatches().toString());
    }

    // ------------------------------------------------- duplicate-category fallback

    @Test(groups = "compare", description = "2 API-1 and 2 API-2 orphans in ONE category: one-to-one SERIAL_FALLBACK "
            + "in original response order, no fund reused")
    public void duplicateCategory_equalCounts_serialFallbackInResponseOrder() {
        for (String id : List.of("R1", "R2", "O1", "O2")) details(id, "Large Cap");
        good("R1"); good("R2");
        ComparisonResult r = run(
            List.of(f("P1", "Cat1"), f("R1", "Large Cap"), f("R2", "Large Cap")),
            List.of(f("P1", "Cat1"), f("O1", "Large Cap"), f("O2", "Large Cap")));

        Assert.assertEquals(r.getAlternateFundAudits().size(), 2);
        Assert.assertTrue(r.getAlternateFundAudits().stream().allMatch(a -> a.getPairingStrategy() == PairingStrategy.SERIAL_FALLBACK));
        Assert.assertEquals(pairOf(r, "R1"), "O1", "1st API-1 orphan pairs with 1st API-2 orphan");
        Assert.assertEquals(pairOf(r, "R2"), "O2", "2nd with 2nd");
        long distinctApi2 = r.getAlternateFundAudits().stream().map(AlternateFundAudit::getApi2PlanId).distinct().count();
        Assert.assertEquals(distinctApi2, 2, "no fund may be used in two pairs");
        Assert.assertTrue(r.getByType(MismatchType.MISSING_FIELD).isEmpty() && r.getByType(MismatchType.EXTRA_FIELD).isEmpty());
        Assert.assertTrue(r.isPassed(), r.getFailingMismatches().toString());
    }

    @Test(groups = "compare", description = "Serial pairing follows the ORIGINAL response order even when the "
            + "API-1 order differs from plan_id order")
    public void duplicateCategory_serialFallback_preservesApiOrderNotIdOrder() {
        for (String id : List.of("Z9", "A1", "Y8", "B2")) details(id, "Large Cap");
        good("Z9"); good("A1");
        ComparisonResult r = run(
            List.of(f("Z9", "Large Cap"), f("A1", "Large Cap")),   // API-1 order: Z9, A1
            List.of(f("Y8", "Large Cap"), f("B2", "Large Cap")));  // API-2 order: Y8, B2
        Assert.assertEquals(pairOf(r, "Z9"), "Y8");
        Assert.assertEquals(pairOf(r, "A1"), "B2");
    }

    // ------------------------------------------------------- unequal / ambiguous

    @Test(groups = "compare", description = "Unequal remaining counts and no shared category: nothing is paired; "
            + "funds are classified MISSING_FIELD / EXTRA_FIELD, never silently dropped")
    public void unequalRemainingCounts_noPairing_missingAndExtra() {
        details("R1", "Alpha"); details("O1", "Beta"); details("O2", "Gamma");
        ComparisonResult r = run(
            List.of(f("P1", "Cat1"), f("R1", "Alpha")),
            List.of(f("P1", "Cat1"), f("O1", "Beta"), f("O2", "Gamma")));
        Assert.assertTrue(r.getAlternateFundAudits().isEmpty());
        Assert.assertEquals(ids(r, MismatchType.MISSING_FIELD), List.of("R1"));
        Assert.assertEquals(ids(r, MismatchType.EXTRA_FIELD), List.of("O1", "O2"));
        Assert.assertTrue(r.isFailed());
    }

    @Test(groups = "compare", description = "Different categories are never treated as alternates just because "
            + "total counts are equal (cross-category serial fallback is OFF by default)")
    public void differentCategory_equalTotals_isNotPaired() {
        details("R1", "Alpha"); details("O1", "Beta");
        good("R1");
        ComparisonResult r = run(List.of(f("P1", "Cat1"), f("R1", "Alpha")), List.of(f("P1", "Cat1"), f("O1", "Beta")));
        Assert.assertTrue(r.getByType(MismatchType.COUNT_MISMATCH).isEmpty(), "totals are equal (2=2)");
        Assert.assertTrue(r.getAlternateFundAudits().isEmpty(), "equal totals must not create a pair");
        Assert.assertEquals(ids(r, MismatchType.MISSING_FIELD), List.of("R1"));
        Assert.assertEquals(ids(r, MismatchType.EXTRA_FIELD), List.of("O1"));
        Assert.assertTrue(r.isFailed(), "equal total counts must never imply PASS");
    }

    @Test(groups = "compare", description = "2 API-1 vs 1 API-2 in one category cannot be paired one-to-one: ONE "
            + "PAIRING_AMBIGUOUS mismatch listing every candidate plan_id and the category; each fund still audited")
    public void ambiguousCandidates_listedWithReason() {
        details("R1", "Hybrid"); details("R2", "Hybrid"); details("O1", "Hybrid");
        ComparisonResult r = run(List.of(f("R1", "Hybrid"), f("R2", "Hybrid")), List.of(f("O1", "Hybrid")));

        List<Mismatch> amb = r.getByType(MismatchType.ALTERNATE_FUND_PAIRING_AMBIGUOUS);
        Assert.assertEquals(amb.size(), 1);
        String msg = amb.get(0).getMessage();
        Assert.assertTrue(msg.contains("R1") && msg.contains("R2") && msg.contains("O1") && msg.contains("Hybrid"), msg);
        Assert.assertEquals(r.getAlternateFundAudits().size(), 3, "every fund keeps a final classification");
        Assert.assertTrue(r.getAlternateFundAudits().stream().allMatch(a -> a.getMatchType() == MatchType.PAIRING_AMBIGUOUS));
        Assert.assertTrue(r.getByType(MismatchType.MISSING_FIELD).isEmpty() && r.getByType(MismatchType.EXTRA_FIELD).isEmpty());
        Assert.assertEquals(RootCause.classify("FAIL", r.getMismatches()), RootCause.PAIRING_AMBIGUOUS);
    }

    // ------------------------------------------------------------ duplicate IDs

    @Test(groups = "compare", description = "A plan_id repeated inside one response is reported, not silently collapsed, "
            + "and is never matched twice")
    public void duplicatePlanIds_reportedAndNotReused() {
        ComparisonResult r = run(List.of(f("P1", "Cat1"), f("P1", "Cat1")), List.of(f("P1", "Cat1")));
        List<Mismatch> dup = r.getByType(MismatchType.DUPLICATE_PLAN_ID);
        Assert.assertEquals(dup.size(), 1);
        Assert.assertTrue(dup.get(0).getMessage().contains("P1"));
        Assert.assertTrue(r.isFailed());
        Assert.assertEquals(RootCause.classify("FAIL", r.getMismatches()), RootCause.PAIRING_AMBIGUOUS);
    }

    @Test(groups = "compare", description = "A fund record with no plan_id cannot be matched and must be reported")
    public void missingPlanId_reported() {
        ComparisonResult r = run(List.of(f("P1", "Cat1"), f(null, "Cat2")), List.of(f("P1", "Cat1")));
        Assert.assertEquals(r.getByType(MismatchType.DUPLICATE_PLAN_ID).size(), 1);
        Assert.assertTrue(r.isFailed());
    }

    // ------------------------------------------------------- no valid alternate

    @Test(groups = "compare", description = "A same-category API-1 fund that fails the opinion rule is ALTERNATE_REJECTED, not PASS")
    public void noValidAlternate_isRejected() {
        details("ALT", "Liquid"); details("ORIG", "Liquid");
        opinions.put("ALT", FundOpinionSnapshot.found("ALT", 2, false, 4, null)); // not Good, not Analyst's Choice
        ComparisonResult r = run(List.of(f("ALT", "Liquid")), List.of(f("ORIG", "Liquid")));
        Assert.assertEquals(r.getAlternateFundAudits().get(0).getMatchType(), MatchType.ALTERNATE_REJECTED);
        Assert.assertTrue(r.isFailed());
        Assert.assertEquals(RootCause.classify("FAIL", r.getMismatches()), RootCause.ALTERNATE_FUND_REJECTED);
    }

    // ------------------------------------------------------------------ legacy

    @Test(groups = "compare", description = "The legacy cross-category fallback is available only when explicitly enabled")
    public void legacyCrossCategoryFallback_onlyWhenEnabled() {
        details("R1", "Alpha"); details("O1", "Beta");
        good("R1");
        AlternateFundValidator.setCrossCategorySerialFallbackForTest(true);
        ComparisonResult r = run(List.of(f("P1", "Cat1"), f("R1", "Alpha")), List.of(f("P1", "Cat1"), f("O1", "Beta")));
        Assert.assertEquals(r.getAlternateFundAudits().size(), 1);
        Assert.assertEquals(r.getAlternateFundAudits().get(0).getMatchType(), MatchType.SERIAL_ALTERNATE_MATCH);
        Assert.assertEquals(r.getAlternateFundAudits().get(0).getPairingStrategy(), PairingStrategy.SERIAL_FALLBACK);
    }

    // ---------------------------------------------------------------- helpers

    private ComparisonResult run(List<FundEntry> api1, List<FundEntry> api2) {
        FundDetailsClient.primeForTest(details);
        FundOpinionClient.primeForTest(opinions);
        return ResponseComparator.compare(TC, response(api1), response(api2));
    }

    private void details(String id, String category) { details.put(id, FundDetailsSnapshot.found(id, category)); }

    private void good(String id) { opinions.put(id, FundOpinionSnapshot.found(id, 1, false, 4, null)); }

    private static String pairOf(ComparisonResult r, String api1PlanId) {
        return r.getAlternateFundAudits().stream().filter(a -> api1PlanId.equals(a.getApi1PlanId()))
            .findFirst().orElseThrow().getApi2PlanId();
    }

    private static List<String> ids(ComparisonResult r, MismatchType t) {
        return r.getByType(t).stream().map(Mismatch::getPlanId).toList();
    }

    private static ExtractedResponse response(List<FundEntry> funds) {
        return ExtractedResponse.success("API", "success", null, "inv", funds, List.<BreakdownEntry>of(), List.of());
    }

    private static FundEntry f(String planId, String category) {
        return FundEntry.builder().planId(planId).planName("Fund " + planId + " Direct-G")
            .categoryId("C-" + category).categoryFmt(category).amount(BigDecimal.valueOf(1000)).legs(new ArrayList<>()).build();
    }
}

package com.vr.portfolioplanner.altfund;

import com.vr.portfolioplanner.compare.FundComparator;
import com.vr.portfolioplanner.config.ConfigReader;
import com.vr.portfolioplanner.compare.Mismatch;
import com.vr.portfolioplanner.compare.MismatchType;
import com.vr.portfolioplanner.response.model.FundEntry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Pairs funds left unmatched by {@code plan_id} across API-1 and API-2, and
 * validates each pairing against 5 business rules. API-2 is always the
 * original/reference fund; API-1 is the alternate candidate. Rules are
 * evaluated <b>only</b> against the API-1 side.
 *
 * <h3>Pairing (deterministic, category_name-based, with a narrow serial fallback)</h3>
 * Orphans on both sides are grouped by {@code category_name} (fetched live via
 * {@link FundDetailsClient}). A category shared by exactly one orphan on each
 * side is a unique pair ({@link MatchType#ALTERNATE_MATCH}/{@link MatchType#ALTERNATE_REJECTED}).
 * A category shared by more than one orphan on either side cannot be uniquely
 * resolved — every fund in that group is reported {@link MatchType#PAIRING_AMBIGUOUS},
 * never guessed. A fetch failure for an orphan's own details makes it
 * {@link MatchType#REQUIRED_DATA_NOT_AVAILABLE} directly.
 *
 * <p>A category shared by the SAME number (n &gt; 1) of orphans on both sides is paired one-to-one by
 * original response order within that category ({@link PairingStrategy#SERIAL_FALLBACK}); unequal group
 * sizes stay {@code PAIRING_AMBIGUOUS}. Orphans with no shared category fall through to
 * MISSING/EXTRA unless the legacy, opt-in cross-category fallback is enabled (see
 * {@link #crossCategorySerialFallbackEnabled()}), in which case they fall to a narrow, explicit serial/order
 * fallback: when, and only when, API-1's total fund count equals API-2's total
 * fund count AND the still-unresolved counts on both sides are equal, they are
 * paired strictly by original response order/position (never re-sorted) —
 * {@link MatchType#SERIAL_ALTERNATE_MATCH}/{@link MatchType#SERIAL_ALTERNATE_REJECTED}.
 * Category-name pairing is always tried first and always takes priority; serial
 * pairing only ever consumes what category-name pairing left genuinely
 * unresolved. Whatever remains after both falls through to the caller's
 * existing MISSING_FIELD/EXTRA_FIELD handling — a real absence, not a substitution.
 *
 * <h3>The 5 rules</h3>
 * See {@link FundClassificationRules} for the (currently empty, extensible)
 * reference data Rules 2 and 4 depend on. Rule 3 (Index Fund) and Rule 5
 * (Watchlist) resolve from data already on hand for every pairing — an empty
 * category_name/tag_name business meaning, not a missing configuration — so
 * neither ever reports {@code REQUIRED_DATA_NOT_AVAILABLE} for that reason.
 */
public final class AlternateFundValidator {

    private static final Logger log = LoggerFactory.getLogger(AlternateFundValidator.class);

    private static final String RULE1_NAME = "Rule 1 - Opinion";
    private static final String RULE2_NAME = "Rule 2 - Prohibited Classification";
    private static final String RULE3_NAME = "Rule 3 - Index Fund";
    private static final String RULE4_NAME = "Rule 4 - Good+NotAnalystPick+1/2/3-Star";
    private static final String RULE5_NAME = "Rule 5 - Analyst's Choice+Watchlisted";
    /** Which API-side the data behind each rule's inputs belongs to (all rules validate the API-1 alternate; Rule 3 also reads API-2). */
    private static final String[] RULE_SOURCE_API = {"API-1", "API-1", "API-1/API-2", "API-1", "API-1"};

    private AlternateFundValidator() {}

    // -------------------------------------------------------------------------
    // Public entry point
    // -------------------------------------------------------------------------

    /**
     * Legacy behaviour, OFF by default: pair orphans that share NO category_name with any counterpart
     * purely by response position when the totals match. That treats unrelated-category funds as
     * alternates only to make counts line up, so it is opt-in via
     * {@code altfund.serial.fallback.across.categories=true}. The duplicate-category (same category,
     * equal group sizes) serial pairing is always on.
     */
    private static volatile Boolean crossCategorySerialOverride;

    static boolean crossCategorySerialFallbackEnabled() {
        Boolean o = crossCategorySerialOverride;
        if (o != null) return o;
        return Boolean.parseBoolean(ConfigReader.getInstance()
            .get("altfund.serial.fallback.across.categories", "false").trim());
    }

    /** Test-only seam; pass {@code null} to restore the configured value. */
    public static void setCrossCategorySerialFallbackForTest(Boolean enabled) {
        crossCategorySerialOverride = enabled;
    }

    /** Whether a pending pair was formed by category_name matching or the serial fallback. */
    enum PairingMethod { CATEGORY, SERIAL }

    /** One pending API-2-original/API-1-alternate pair awaiting business-rule validation. */
    private record PendingPair(String api2PlanId, String api1PlanId, PairingMethod method) {}

    /**
     * Pairs and validates every fund left unmatched by {@code plan_id} after
     * direct matching. {@code unmatched1}/{@code unmatched2} are consumed
     * (paired, ambiguous, or data-gapped) plan_ids are reported back via
     * {@link PairingOutcome#getConsumedApi1()}/{@link PairingOutcome#getConsumedApi2()}
     * so the caller can remove them before falling back to its own
     * MISSING_FIELD/EXTRA_FIELD handling for whatever remains.
     *
     * @param totalApi1Count API-1's total fund count for the row (all funds, not just orphans) —
     *                       used only to gate serial-fallback eligibility
     * @param totalApi2Count API-2's total fund count for the row — used only to gate serial-fallback eligibility
     * @param serial1        1-based original response position of every API-1 plan_id, for logging only
     * @param serial2        1-based original response position of every API-2 plan_id, for logging only
     */
    public static PairingOutcome pairAndValidate(
            String testCaseId,
            Map<String, FundEntry> unmatched1,
            Map<String, FundEntry> unmatched2,
            BigDecimal amountTolerance,
            int totalApi1Count,
            int totalApi2Count,
            Map<String, Integer> serial1,
            Map<String, Integer> serial2) {

        PairingOutcome outcome = new PairingOutcome();
        if (unmatched1.isEmpty() || unmatched2.isEmpty()) return outcome;

        log.info("[{}] ALTERNATE CANDIDATE SEARCH START — api1Orphans={} api2Orphans={}",
            testCaseId, unmatched1.keySet(), unmatched2.keySet());

        // 1. Fund Details for every orphan on both sides; a fetch failure is a direct data gap.
        Map<String, FundDetailsSnapshot> details1 = new LinkedHashMap<>();
        Map<String, FundDetailsSnapshot> details2 = new LinkedHashMap<>();
        fetchDetailsOrGap(testCaseId, unmatched1, details1, outcome, true);
        fetchDetailsOrGap(testCaseId, unmatched2, details2, outcome, false);

        // 2. Group successfully-fetched orphans by category_name.
        Map<String, List<String>> byCategory1 = groupByCategory(details1);
        Map<String, List<String>> byCategory2 = groupByCategory(details2);

        Set<String> sharedCategories = new LinkedHashSet<>(byCategory1.keySet());
        sharedCategories.retainAll(byCategory2.keySet());

        List<PendingPair> uniquePairs = new ArrayList<>();

        for (String category : sharedCategories) {
            List<String> list1 = byCategory1.get(category);
            List<String> list2 = byCategory2.get(category);

            if (list1.size() == list2.size()) {
                // 1:1 is a unique CATEGORY pair. n:n (n > 1) is a duplicate-category group that
                // category_name alone cannot resolve, but it is provably one-to-one by count and
                // stays inside one category, so it is paired by original response order (SERIAL).
                PairingMethod method = list1.size() == 1 ? PairingMethod.CATEGORY : PairingMethod.SERIAL;
                for (int i = 0; i < list1.size(); i++) {
                    uniquePairs.add(new PendingPair(list2.get(i), list1.get(i), method));
                    outcome.consumedApi1.add(list1.get(i));
                    outcome.consumedApi2.add(list2.get(i));
                    log.info("[{}] ALTERNATE PAIRING DECISION — category_name='{}': API-2 original={} "
                            + "<-> API-1 alternate={} (method={}{})",
                        testCaseId, category, list2.get(i), list1.get(i), method,
                        method == PairingMethod.SERIAL
                            ? ", duplicate category, " + list1.size() + ":" + list2.size()
                              + " by response order, serial " + serial1.get(list1.get(i))
                              + "<->" + serial2.get(list2.get(i))
                            : "");
                }
            } else {
                String reason = String.format(
                    "%d candidate(s) on API-1 side %s / %d candidate(s) on API-2 side %s share category_name '%s' "
                    + "and cannot be paired one-to-one",
                    list1.size(), list1, list2.size(), list2, category);
                log.info("[{}] ALTERNATE PAIRING DECISION — category_name='{}': PAIRING_AMBIGUOUS — "
                        + "api1Candidates={} api2Candidates={}",
                    testCaseId, category, list1, list2);
                emitAmbiguousGroup(testCaseId, outcome, category, reason, list1, list2, unmatched1, unmatched2);
                outcome.consumedApi1.addAll(list1);
                outcome.consumedApi2.addAll(list2);
            }
        }

        // 2b. Serial/order fallback — ONLY for orphans category-matching could not resolve at
        // all (no shared category_name on the other side; the ambiguous case above is already
        // resolved and excluded). Fires only when API-1's total fund count equals API-2's total
        // fund count AND the still-unresolved counts on both sides are equal. Pairs strictly by
        // original response order (the natural iteration order of unmatched1/unmatched2, which
        // are never re-sorted anywhere in this pipeline) — never by plan_id or category_name.
        List<String> remaining1 = unmatched1.keySet().stream()
            .filter(id -> !outcome.consumedApi1.contains(id)).collect(Collectors.toList());
        List<String> remaining2 = unmatched2.keySet().stream()
            .filter(id -> !outcome.consumedApi2.contains(id)).collect(Collectors.toList());

        if (!remaining1.isEmpty() && !remaining2.isEmpty()
                && crossCategorySerialFallbackEnabled()
                && totalApi1Count == totalApi2Count
                && remaining1.size() == remaining2.size()) {
            log.info("[{}] SERIAL FALLBACK ELIGIBLE — {} fund(s) per side left unresolved by "
                    + "category_name; api1Total={} api2Total={} (equal) and remaining counts equal "
                    + "— pairing strictly by original response order",
                testCaseId, remaining1.size(), totalApi1Count, totalApi2Count);
            for (int i = 0; i < remaining1.size(); i++) {
                String api1PlanId = remaining1.get(i);
                String api2PlanId = remaining2.get(i);
                uniquePairs.add(new PendingPair(api2PlanId, api1PlanId, PairingMethod.SERIAL));
                outcome.consumedApi1.add(api1PlanId);
                outcome.consumedApi2.add(api2PlanId);
                FundEntry f1 = unmatched1.get(api1PlanId);
                FundEntry f2 = unmatched2.get(api2PlanId);
                log.info("[{}] SERIAL PAIRING DECISION — API-1 original serial={} plan_id={} "
                        + "fund_name='{}' <-> API-2 original serial={} plan_id={} fund_name='{}' "
                        + "— pairing method=SERIAL",
                    testCaseId, serial1.get(api1PlanId), api1PlanId, f1.getPlanName(),
                    serial2.get(api2PlanId), api2PlanId, f2.getPlanName());
            }
        } else if (!remaining1.isEmpty() || !remaining2.isEmpty()) {
            log.info("[{}] NO PAIRING FOR REMAINING FUNDS — api1Remaining={} api2Remaining={} "
                    + "api1Total={} api2Total={} crossCategorySerialFallback={} (they share no category_name "
                    + "with a counterpart, so they are not substitutes; they fall through to "
                    + "MISSING_FIELD/EXTRA_FIELD)",
                testCaseId, remaining1, remaining2, totalApi1Count, totalApi2Count,
                crossCategorySerialFallbackEnabled());
        }

        // If a Fund Details fetch failed for any orphan on either side, no remaining unconsumed
        // orphan on the OTHER side can be confidently declared genuinely missing/extra either — its
        // true category can't be ruled out as a match for the one that failed. Gap them too rather
        // than guess.
        boolean anyDetailsFetchFailure = details1.size() < unmatched1.size() || details2.size() < unmatched2.size();
        if (anyDetailsFetchFailure) {
            for (Map.Entry<String, FundDetailsSnapshot> e : details1.entrySet()) {
                if (outcome.consumedApi1.contains(e.getKey())) continue;
                emitUnresolvedDueToSiblingFailure(testCaseId, outcome, unmatched1.get(e.getKey()), true);
                outcome.consumedApi1.add(e.getKey());
            }
            for (Map.Entry<String, FundDetailsSnapshot> e : details2.entrySet()) {
                if (outcome.consumedApi2.contains(e.getKey())) continue;
                emitUnresolvedDueToSiblingFailure(testCaseId, outcome, unmatched2.get(e.getKey()), false);
                outcome.consumedApi2.add(e.getKey());
            }
        }

        if (uniquePairs.isEmpty()) return outcome;

        // 3. One batched Fund Opinion fetch for all API-1 alternates in the confirmed pairs.
        List<String> api1PlanIds = uniquePairs.stream().map(PendingPair::api1PlanId).collect(Collectors.toList());
        Map<String, FundOpinionSnapshot> opinions;
        String opinionFetchError = null;
        try {
            opinions = FundOpinionClient.fetch(api1PlanIds);
        } catch (FundDataUnavailableException e) {
            opinions = Map.of();
            opinionFetchError = e.getMessage();
            log.warn("fund-opinion-data fetch failed for {} alternate candidate(s): {}",
                api1PlanIds.size(), e.getMessage());
        }

        for (PendingPair pair : uniquePairs) {
            String api2PlanId = pair.api2PlanId();
            String api1PlanId = pair.api1PlanId();
            FundEntry api2Fund = unmatched2.get(api2PlanId);
            FundEntry api1Fund = unmatched1.get(api1PlanId);
            FundOpinionSnapshot opinion = opinions.getOrDefault(api1PlanId, FundOpinionSnapshot.notFound(api1PlanId));
            FundDetailsSnapshot details = details1.get(api1PlanId);
            FundDetailsSnapshot api2Details = details2.get(api2PlanId);

            AlternateFundAudit audit = evaluateAlternate(
                testCaseId, api2Fund, api1Fund, opinion, opinionFetchError, details, api2Details, pair.method());
            outcome.audits.add(audit);
            log.info("[{}] ALTERNATE BUSINESS-RULE VALIDATION — pairingMethod={} api2Original={} "
                    + "api1Alternate={} matchType={} rule1={} rule2={} rule3={} rule4={} rule5={} finalResult={}",
                testCaseId, pair.method(), api2PlanId, api1PlanId, audit.getMatchType(),
                audit.getRule1().getOutcome(), audit.getRule2().getOutcome(), audit.getRule3().getOutcome(),
                audit.getRule4().getOutcome(), audit.getRule5().getOutcome(), audit.getFinalResult());
            emitMismatchForAudit(testCaseId, outcome, audit, api2Fund, api1Fund, amountTolerance);
        }

        return outcome;
    }

    // -------------------------------------------------------------------------
    // Rule evaluation
    // -------------------------------------------------------------------------

    /** Evaluates all 5 rules against the API-1 alternate and combines them into one audit row. */
    static AlternateFundAudit evaluateAlternate(
            String testCaseId, FundEntry api2Original, FundEntry api1Alternate,
            FundOpinionSnapshot opinion, String opinionFetchError, FundDetailsSnapshot details,
            FundDetailsSnapshot api2Details, PairingMethod pairingMethod) {
        return evaluateAlternate(testCaseId, api2Original, api1Alternate, opinion, opinionFetchError,
            details, api2Details, pairingMethod, FundClassificationRules.Config.DEFAULT);
    }

    static AlternateFundAudit evaluateAlternate(
            String testCaseId, FundEntry api2Original, FundEntry api1Alternate,
            FundOpinionSnapshot opinion, String opinionFetchError, FundDetailsSnapshot details,
            FundDetailsSnapshot api2Details, PairingMethod pairingMethod, FundClassificationRules.Config cfg) {

        RuleResult r1 = evaluateRule1(opinion, opinionFetchError);
        RuleResult r2 = evaluateRule2(details, cfg);
        RuleResult r3 = evaluateRule3(api2Original.getPlanName(), api2Details.getCategoryName(), details.getCategoryName());
        RuleResult r4 = evaluateRule4(opinion, opinionFetchError, details, cfg);
        RuleResult r5 = evaluateRule5(opinion, opinionFetchError, cfg);

        List<RuleResult> rules = List.of(r1, r2, r3, r4, r5);
        List<String> names = List.of(RULE1_NAME, RULE2_NAME, RULE3_NAME, RULE4_NAME, RULE5_NAME);

        boolean anyFail = rules.stream().anyMatch(r -> r.getOutcome() == RuleOutcome.FAIL);
        boolean anyGap  = rules.stream().anyMatch(r -> r.getOutcome() == RuleOutcome.REQUIRED_DATA_NOT_AVAILABLE);
        boolean serial  = pairingMethod == PairingMethod.SERIAL;

        MatchType matchType;
        String finalResult;
        if (anyFail) {
            matchType = serial ? MatchType.SERIAL_ALTERNATE_REJECTED : MatchType.ALTERNATE_REJECTED;
            finalResult = "FAIL";
        } else if (anyGap) {
            matchType = MatchType.REQUIRED_DATA_NOT_AVAILABLE;
            finalResult = "REQUIRED_DATA_NOT_AVAILABLE";
        } else {
            matchType = serial ? MatchType.SERIAL_ALTERNATE_MATCH : MatchType.ALTERNATE_MATCH;
            finalResult = "PASS";
        }

        StringBuilder failedCondition = new StringBuilder();
        for (int i = 0; i < rules.size(); i++) {
            RuleOutcome o = rules.get(i).getOutcome();
            if (o == RuleOutcome.FAIL || o == RuleOutcome.REQUIRED_DATA_NOT_AVAILABLE) {
                if (failedCondition.length() > 0) failedCondition.append("; ");
                failedCondition.append(names.get(i)).append(" [").append(o).append("] ")
                    .append(rules.get(i).getReason());
            }
        }

        AlternateFundAudit.Builder audit = AlternateFundAudit.builder(testCaseId)
            .api2Plan(api2Original.getPlanId(), api2Original.getPlanName())
            .api1Plan(api1Alternate.getPlanId(), api1Alternate.getPlanName())
            .pairingStrategy(serial ? PairingStrategy.SERIAL_FALLBACK : PairingStrategy.CATEGORY_MATCH)
            .matchType(matchType)
            .api1CategoryName(details.getCategoryName())
            .api1Opinion(opinion.getOpinionTypeId(), opinion.getIsAnalystPick(), opinion.getVrRating(), opinion.getTagName())
            .rules(r1, r2, r3, r4, r5)
            .failedCondition(failedCondition.toString())
            .finalResult(finalResult);

        for (int i = 0; i < rules.size(); i++) {
            if (rules.get(i).getOutcome() == RuleOutcome.REQUIRED_DATA_NOT_AVAILABLE) {
                String field = rules.get(i).getMissingField();
                audit.gap(RULE_SOURCE_API[i],
                    field != null ? field : "(see reason)", names.get(i),
                    "Supply the missing field/reference value (" + (field != null ? field : "see reason")
                    + ") from the business owner or Fund Opinion/Fund Details source, then re-run this test case");
                break;
            }
        }
        return audit.build();
    }

    /** Rule 1 — Opinion: must be Analyst's Choice ({@code is_analyst_pick=true}) or Good ({@code opinion_type_id=1}). */
    private static RuleResult evaluateRule1(FundOpinionSnapshot opinion, String opinionFetchError) {
        if (opinionFetchError != null) {
            return RuleResult.dataUnavailable("fund-opinion-data unavailable: " + opinionFetchError,
                "fund-opinion-data response");
        }
        if (!opinion.isFound()) {
            return RuleResult.fail("plan_id not present in fund-opinion-data (no positive opinion)");
        }
        if (Boolean.TRUE.equals(opinion.getIsAnalystPick())) {
            return RuleResult.pass("is_analyst_pick=true (Analyst's Choice)");
        }
        Integer t = opinion.getOpinionTypeId();
        if (t == null) {
            return RuleResult.dataUnavailable("opinion_type_id missing in fund-opinion-data response", "opinion_type_id");
        }
        return t == 1
            ? RuleResult.pass("opinion_type_id=1 (Good Fund)")
            : RuleResult.fail("opinion_type_id=" + t + " (!= 1) and not Analyst's Choice");
    }

    /**
     * Rule 2 — Prohibited classification (ETF / closed-end / solution-oriented).
     * {@link FundClassificationRules#PROHIBITED_CATEGORY_NAMES} being empty means
     * no classification is documented as prohibited yet — it is reference data
     * to fail specific categories against, not a precondition for evaluating the
     * rule at all, so an empty list simply never fails anything (PASS).
     */
    private static RuleResult evaluateRule2(FundDetailsSnapshot details, FundClassificationRules.Config cfg) {
        String cat = details.getCategoryName();
        if (cat == null) {
            return RuleResult.dataUnavailable("category_name missing from Fund Details response", "category_name");
        }
        return cfg.prohibitedCategoryNames().contains(cat)
            ? RuleResult.fail("category_name '" + cat + "' is a prohibited classification")
            : RuleResult.pass("category_name '" + cat + "' not in prohibited list"
                + (cfg.prohibitedCategoryNames().isEmpty()
                    ? " (NOTE: prohibited-category list is empty/unconfigured — rule not effectively enforced)" : ""));
    }

    /**
     * Rule 3 — Index Fund exception: an Index Fund can only be replaced by
     * another Index Fund. Evaluated from the API-2 original fund's own
     * category_name (already on hand from pairing) — there is no model-slot
     * requirement involved.
     */
    private static RuleResult evaluateRule3(String api2PlanName, String api2CategoryName, String api1CategoryName) {
        if (!isIndexFundCategory(api2CategoryName)) {
            // Fund Details exposes only the SEBI category_name (e.g. "Equity: Large Cap" for an index
            // fund), so a category-name check alone cannot rule an index fund out. If the original's
            // own name says "Index", NOT_APPLICABLE would be a guess — report the gap instead.
            if (nameSuggestsIndexFund(api2PlanName)) {
                return RuleResult.dataUnavailable("API-2 original '" + api2PlanName + "' looks like an Index Fund "
                    + "by name but its category_name '" + api2CategoryName + "' does not identify it as one; "
                    + "no authoritative index-fund flag is available to decide this rule",
                    "index-fund classification (no flag in Fund Details; category_name='" + api2CategoryName + "')");
            }
            return RuleResult.notApplicable(
                "API-2 original category_name '" + api2CategoryName + "' is not an Index Fund");
        }
        return isIndexFundCategory(api1CategoryName)
            ? RuleResult.pass("API-2 original is an Index Fund and API-1 alternate category_name '"
                + api1CategoryName + "' is also an Index Fund")
            : RuleResult.fail("API-2 original is an Index Fund but API-1 alternate category_name '"
                + api1CategoryName + "' is not an Index Fund");
    }

    /** Whole-word "index" in a fund name — used only to detect an unresolvable Rule 3, never to classify. */
    private static boolean nameSuggestsIndexFund(String planName) {
        return planName != null && planName.toLowerCase().matches(".*\\bindex\\b.*");
    }

    /** Category-name-based Index Fund detection — no separate reference list needed or maintained. */
    private static boolean isIndexFundCategory(String categoryName) {
        return categoryName != null && categoryName.toLowerCase().contains("index");
    }

    /** Rule 4 — Good + not Analyst's Choice + 1/2/3-star. No "not-rated" exception applied yet. */
    private static RuleResult evaluateRule4(
            FundOpinionSnapshot opinion, String opinionFetchError, FundDetailsSnapshot details,
            FundClassificationRules.Config cfg) {
        if (opinionFetchError != null) {
            return RuleResult.dataUnavailable("fund-opinion-data unavailable: " + opinionFetchError, "fund-opinion-data response");
        }
        if (!opinion.isFound() || !Integer.valueOf(1).equals(opinion.getOpinionTypeId())) {
            return RuleResult.notApplicable("fund is not opinion_type_id=1 (Good Fund)");
        }
        Boolean pick = opinion.getIsAnalystPick();
        if (pick == null) {
            return RuleResult.dataUnavailable("is_analyst_pick missing in fund-opinion-data response", "is_analyst_pick");
        }
        if (Boolean.TRUE.equals(pick)) {
            return RuleResult.pass("is_analyst_pick=true (Analyst's Choice)");
        }
        String category = details.getCategoryName();
        if (category != null && cfg.notRatedCategoryNames().contains(category)) {
            return RuleResult.notApplicable("category_name '" + category + "' is exempt (not rated)");
        }
        Integer rating = opinion.getVrRating();
        if (rating == null) {
            // A null rating is exactly what a not-rated category looks like — without the exception
            // list it cannot be told apart from a genuinely missing value.
            return RuleResult.dataUnavailable("vr_rating missing in fund-opinion-data response and "
                + "category_name '" + category + "' is not in the (empty/unconfigured) not-rated exception list",
                "vr_rating / FundClassificationRules.NOT_RATED_CATEGORY_NAMES");
        }
        return (rating >= 1 && rating <= 3)
            ? RuleResult.fail("Good fund, not Analyst's Choice, vr_rating=" + rating + " (1-3 star)")
            : RuleResult.pass("vr_rating=" + rating + " (not 1-3 star)");
    }

    /**
     * Rule 5 — Analyst's Choice + Watchlisted.
     *
     * <p>{@code tag_name == null} is a valid, meaningful business value: it means the fund is
     * NOT present in the Watchlist. It is therefore never {@link RuleOutcome#REQUIRED_DATA_NOT_AVAILABLE}
     * — only a non-null {@code tag_name} whose meaning can't be resolved (because
     * {@link FundClassificationRules#WATCHLIST_TAG_VALUE} isn't configured yet) falls back to that.
     */
    private static RuleResult evaluateRule5(FundOpinionSnapshot opinion, String opinionFetchError,
                                            FundClassificationRules.Config cfg) {
        if (opinionFetchError != null) {
            return RuleResult.dataUnavailable("fund-opinion-data unavailable: " + opinionFetchError, "fund-opinion-data response");
        }
        Boolean pick = opinion.getIsAnalystPick();
        if (!Boolean.TRUE.equals(pick)) {
            return RuleResult.notApplicable("not Analyst's Choice (is_analyst_pick != true)");
        }
        String tag = opinion.getTagName();
        if (tag == null) {
            return RuleResult.pass("Analyst's Choice fund is not watchlisted (tag_name=null)");
        }
        if (tag.isBlank()) {
            // A blank tag carries no label, so it cannot equal ANY watchlist value — it is "no tag",
            // independent of what the exact WATCHLISTED string turns out to be. (Business owner
            // should still confirm that "" and null are interchangeable in the Fund Opinion contract.)
            return RuleResult.pass("Analyst's Choice fund has a blank tag_name (no tag, so not watchlisted)");
        }
        if (cfg.watchlistTagValue() == null) {
            return RuleResult.dataUnavailable(
                "tag_name='" + tag + "' present but exact WATCHLIST value not configured",
                "FundClassificationRules.WATCHLIST_TAG_VALUE (exact tag_name meaning WATCHLISTED)");
        }
        return cfg.watchlistTagValue().equalsIgnoreCase(tag)
            ? RuleResult.fail("Analyst's Choice fund is watchlisted")
            : RuleResult.pass("tag_name='" + tag + "' does not indicate watchlist");
    }

    // -------------------------------------------------------------------------
    // Pairing helpers
    // -------------------------------------------------------------------------

    private static void fetchDetailsOrGap(
            String testCaseId, Map<String, FundEntry> orphans,
            Map<String, FundDetailsSnapshot> successOut, PairingOutcome outcome, boolean isApi1Side) {

        for (Map.Entry<String, FundEntry> e : orphans.entrySet()) {
            String planId = e.getKey();
            try {
                successOut.put(planId, FundDetailsClient.fetch(planId));
            } catch (FundDataUnavailableException ex) {
                FundEntry fund = e.getValue();
                String reason = "Fund Details unavailable for plan_id=" + planId + ": " + ex.getMessage();

                AlternateFundAudit.Builder b = AlternateFundAudit.builder(testCaseId)
                    .matchType(MatchType.REQUIRED_DATA_NOT_AVAILABLE)
                    .failedCondition(reason)
                    .finalResult("REQUIRED_DATA_NOT_AVAILABLE")
                    .gap(isApi1Side ? "API-1" : "API-2", "category_name (Fund Details plan_id=" + planId + ")",
                        "Pairing (Fund Details lookup)",
                        "Check the Fund Details endpoint/QA availability for this plan_id and re-run");
                if (isApi1Side) b.api1Plan(planId, fund.getPlanName());
                else            b.api2Plan(planId, fund.getPlanName());
                outcome.audits.add(b.build());

                Mismatch.Builder mb = Mismatch.builder(testCaseId, MismatchType.ALTERNATE_FUND_DATA_UNAVAILABLE)
                    .fieldPath("funds_data.data[plan_id=" + planId + "]")
                    .planId(planId)
                    .message(reason + " — cannot determine category_name for pairing");
                if (isApi1Side) {
                    mb.api1Value(planId).api2Value("(unknown)")
                      .api1FundName(fund.getPlanName()).api2FundName("(unknown)");
                } else {
                    mb.api1Value("(unknown)").api2Value(planId)
                      .api1FundName("(unknown)").api2FundName(fund.getPlanName());
                }
                outcome.mismatches.add(mb.build());

                if (isApi1Side) outcome.consumedApi1.add(planId); else outcome.consumedApi2.add(planId);
            }
        }
    }

    /**
     * One audit row per fund in the group (so no fund leaves comparison unclassified) but a single
     * mismatch for the group — they share one root cause and must not be counted three times.
     */
    private static void emitAmbiguousGroup(
            String testCaseId, PairingOutcome outcome, String category, String reason,
            List<String> api1Ids, List<String> api2Ids,
            Map<String, FundEntry> unmatched1, Map<String, FundEntry> unmatched2) {

        String action = "Business owner to confirm which API-1 fund replaces which API-2 fund in category '"
            + category + "', or supply an authoritative pairing key; not guessed";
        for (String id : api1Ids) {
            FundEntry f = unmatched1.get(id);
            outcome.audits.add(AlternateFundAudit.builder(testCaseId)
                .api1Plan(f.getPlanId(), f.getPlanName())
                .matchType(MatchType.PAIRING_AMBIGUOUS)
                .api1CategoryName(category)
                .failedCondition(reason)
                .finalResult("PAIRING_AMBIGUOUS")
                .gap("API-1/API-2", "category_name", "Pairing (duplicate category)", action)
                .build());
        }
        for (String id : api2Ids) {
            FundEntry f = unmatched2.get(id);
            outcome.audits.add(AlternateFundAudit.builder(testCaseId)
                .api2Plan(f.getPlanId(), f.getPlanName())
                .matchType(MatchType.PAIRING_AMBIGUOUS)
                .api1CategoryName(category)
                .failedCondition(reason)
                .finalResult("PAIRING_AMBIGUOUS")
                .gap("API-1/API-2", "category_name", "Pairing (duplicate category)", action)
                .build());
        }

        outcome.mismatches.add(Mismatch.builder(testCaseId, MismatchType.ALTERNATE_FUND_PAIRING_AMBIGUOUS)
            .fieldPath("funds_data.data[category_name=" + category + "]")
            .api1Value("plan_ids=" + api1Ids)
            .api2Value("plan_ids=" + api2Ids)
            .api1FundName(names(api1Ids, unmatched1))
            .api2FundName(names(api2Ids, unmatched2))
            .message("PAIRING_AMBIGUOUS category_name='" + category + "': " + reason)
            .build());
    }

    private static String names(List<String> ids, Map<String, FundEntry> funds) {
        return ids.stream().map(id -> funds.get(id).getPlanName()).collect(Collectors.joining(" | "));
    }

    private static void emitUnresolvedDueToSiblingFailure(
            String testCaseId, PairingOutcome outcome, FundEntry fund, boolean isApi1Side) {

        String reason = "Fund Details unavailable for one or more candidate(s) on the other side; "
            + "plan_id='" + fund.getPlanId() + "' cannot be confirmed as genuinely unmatched";

        AlternateFundAudit.Builder b = AlternateFundAudit.builder(testCaseId)
            .matchType(MatchType.REQUIRED_DATA_NOT_AVAILABLE)
            .failedCondition(reason)
            .finalResult("REQUIRED_DATA_NOT_AVAILABLE")
            .gap(isApi1Side ? "API-1" : "API-2", "category_name (sibling Fund Details lookup failed)",
                "Pairing (Fund Details lookup)",
                "Resolve the failed Fund Details lookup for the sibling plan_id and re-run");
        if (isApi1Side) b.api1Plan(fund.getPlanId(), fund.getPlanName());
        else            b.api2Plan(fund.getPlanId(), fund.getPlanName());
        outcome.audits.add(b.build());

        Mismatch.Builder mb = Mismatch.builder(testCaseId, MismatchType.ALTERNATE_FUND_DATA_UNAVAILABLE)
            .fieldPath("funds_data.data[plan_id=" + fund.getPlanId() + "]")
            .planId(fund.getPlanId())
            .message(reason);
        if (isApi1Side) {
            mb.api1Value(fund.getPlanId()).api2Value("(unknown)")
              .api1FundName(fund.getPlanName()).api2FundName("(unknown)");
        } else {
            mb.api1Value("(unknown)").api2Value(fund.getPlanId())
              .api1FundName("(unknown)").api2FundName(fund.getPlanName());
        }
        outcome.mismatches.add(mb.build());
    }

    private static void emitMismatchForAudit(
            String testCaseId, PairingOutcome outcome, AlternateFundAudit audit,
            FundEntry api2Fund, FundEntry api1Fund, BigDecimal amountTolerance) {

        String api1PlanId = api1Fund.getPlanId();
        String api2PlanId = api2Fund.getPlanId();

        switch (audit.getMatchType()) {
            case ALTERNATE_MATCH -> {
                outcome.mismatches.add(Mismatch.builder(testCaseId, MismatchType.ALTERNATE_FUND_MATCH)
                    .fieldPath("funds_data.data[plan_id=" + api1PlanId + "]")
                    .api1Value(api1PlanId).api2Value(api2PlanId)
                    .planId(api1PlanId).api1FundName(api1Fund.getPlanName()).api2FundName(api2Fund.getPlanName())
                    .message("API-1 alternate plan_id='" + api1PlanId + "' accepted as a valid substitute for "
                        + "API-2 original plan_id='" + api2PlanId + "' (category_name='"
                        + audit.getApi1CategoryName() + "'); all applicable business rules passed")
                    .build());
                outcome.mismatches.addAll(
                    FundComparator.compareAmountAndLegs(testCaseId, api1Fund, api2Fund, amountTolerance));
            }
            case SERIAL_ALTERNATE_MATCH -> {
                outcome.mismatches.add(Mismatch.builder(testCaseId, MismatchType.ALTERNATE_FUND_MATCH)
                    .fieldPath("funds_data.data[plan_id=" + api1PlanId + "]")
                    .api1Value(api1PlanId).api2Value(api2PlanId)
                    .planId(api1PlanId).api1FundName(api1Fund.getPlanName()).api2FundName(api2Fund.getPlanName())
                    .message("API-1 alternate plan_id='" + api1PlanId + "' accepted as a valid substitute for "
                        + "API-2 original plan_id='" + api2PlanId + "' (paired by original response "
                        + "order/serial position — category_name did not match on either side); "
                        + "all applicable business rules passed")
                    .build());
                outcome.mismatches.addAll(
                    FundComparator.compareAmountAndLegs(testCaseId, api1Fund, api2Fund, amountTolerance));
            }
            case ALTERNATE_REJECTED -> outcome.mismatches.add(
                Mismatch.builder(testCaseId, MismatchType.ALTERNATE_FUND_REJECTED)
                    .fieldPath("funds_data.data[plan_id=" + api1PlanId + "]")
                    .api1Value(api1PlanId).api2Value(api2PlanId)
                    .planId(api1PlanId).api1FundName(api1Fund.getPlanName()).api2FundName(api2Fund.getPlanName())
                    .message("API-1 alternate plan_id='" + api1PlanId + "' rejected as a substitute for API-2 "
                        + "original plan_id='" + api2PlanId + "': " + audit.getFailedCondition())
                    .build());
            case SERIAL_ALTERNATE_REJECTED -> outcome.mismatches.add(
                Mismatch.builder(testCaseId, MismatchType.ALTERNATE_FUND_REJECTED)
                    .fieldPath("funds_data.data[plan_id=" + api1PlanId + "]")
                    .api1Value(api1PlanId).api2Value(api2PlanId)
                    .planId(api1PlanId).api1FundName(api1Fund.getPlanName()).api2FundName(api2Fund.getPlanName())
                    .message("API-1 alternate plan_id='" + api1PlanId + "' rejected as a substitute for API-2 "
                        + "original plan_id='" + api2PlanId + "' (paired by original response order/serial "
                        + "position): " + audit.getFailedCondition())
                    .build());
            case REQUIRED_DATA_NOT_AVAILABLE -> outcome.mismatches.add(
                Mismatch.builder(testCaseId, MismatchType.ALTERNATE_FUND_DATA_UNAVAILABLE)
                    .fieldPath("funds_data.data[plan_id=" + api1PlanId + "]")
                    .api1Value(api1PlanId).api2Value(api2PlanId)
                    .planId(api1PlanId).api1FundName(api1Fund.getPlanName()).api2FundName(api2Fund.getPlanName())
                    .message("Cannot determine whether API-1 alternate plan_id='" + api1PlanId + "' is a valid "
                        + "substitute for API-2 original plan_id='" + api2PlanId + "': " + audit.getFailedCondition())
                    .build());
            default -> throw new IllegalStateException(
                "Unexpected matchType for a paired candidate: " + audit.getMatchType());
        }
    }

    private static Map<String, List<String>> groupByCategory(Map<String, FundDetailsSnapshot> details) {
        Map<String, List<String>> byCategory = new LinkedHashMap<>();
        for (Map.Entry<String, FundDetailsSnapshot> e : details.entrySet()) {
            String cat = e.getValue().getCategoryName();
            if (cat == null || cat.isBlank()) continue; // fetched fine, but no category — can't pair; falls to MISSING/EXTRA
            byCategory.computeIfAbsent(cat, k -> new ArrayList<>()).add(e.getKey());
        }
        return byCategory;
    }

    // -------------------------------------------------------------------------
    // Result holder
    // -------------------------------------------------------------------------

    public static final class PairingOutcome {
        private final List<Mismatch> mismatches = new ArrayList<>();
        private final List<AlternateFundAudit> audits = new ArrayList<>();
        private final Set<String> consumedApi1 = new LinkedHashSet<>();
        private final Set<String> consumedApi2 = new LinkedHashSet<>();

        public List<Mismatch> getMismatches()           { return mismatches; }
        public List<AlternateFundAudit> getAudits()     { return audits; }
        public Set<String> getConsumedApi1()            { return consumedApi1; }
        public Set<String> getConsumedApi2()            { return consumedApi2; }
    }
}

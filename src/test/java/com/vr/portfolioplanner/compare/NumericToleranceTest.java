package com.vr.portfolioplanner.compare;

import org.testng.Assert;
import org.testng.annotations.Test;

import java.math.BigDecimal;
import java.util.Optional;

/** Amount comparison: exact BigDecimal arithmetic, inclusive tolerance, full diagnostic detail. */
public class NumericToleranceTest {

    private static final BigDecimal TOL = new BigDecimal("100");

    private static Optional<Mismatch> cmp(String a, String b) {
        return ValueComparator.compareAmounts("TC", "funds_data.data[plan_id=1].investment_amount",
            new BigDecimal(a), new BigDecimal(b), TOL);
    }

    @Test(groups = "compare", description = "Difference below tolerance passes")
    public void belowTolerance_passes() {
        Assert.assertTrue(cmp("1000", "1099.99").isEmpty());
    }

    @Test(groups = "compare", description = "Difference exactly equal to tolerance passes (inclusive bound), both directions")
    public void exactlyAtTolerance_passes() {
        Assert.assertTrue(cmp("1000", "1100").isEmpty());
        Assert.assertTrue(cmp("1100", "1000").isEmpty());
        Assert.assertTrue(cmp("1000", "1100.00").isEmpty(), "scale must not matter (100 vs 100.00)");
    }

    @Test(groups = "compare", description = "Difference just above tolerance fails")
    public void aboveTolerance_fails() {
        Assert.assertTrue(cmp("1000", "1100.01").isPresent());
        Assert.assertTrue(cmp("1100.01", "1000").isPresent());
    }

    @Test(groups = "compare", description = "A binary-float artefact (1284722 vs 1284722.2222222222) is not a false failure")
    public void floatingPointRepresentation_isNotAFailure() {
        Assert.assertTrue(cmp("1284722", "1284722.2222222222").isEmpty());
        // and an exact-decimal value that would be inexact as a double sits exactly on the bound
        Assert.assertTrue(ValueComparator.compareAmounts("TC", "f", new BigDecimal("0.3"),
            new BigDecimal("0.1").add(new BigDecimal("0.2")), BigDecimal.ZERO).isEmpty());
    }

    @Test(groups = "compare", description = "A failing amount reports expected, actual, difference, tolerance and the reason")
    public void failure_carriesFullDetail() {
        Mismatch m = cmp("12917", "11800").orElseThrow();
        Assert.assertEquals(m.getMismatchType(), MismatchType.BUSINESS_VALUE_MISMATCH);
        Assert.assertEquals(m.getApi1Value(), "12917");
        Assert.assertEquals(m.getApi2Value(), "11800");
        Assert.assertEquals(new BigDecimal(m.getDifference()).compareTo(new BigDecimal("1117")), 0);
        Assert.assertEquals(new BigDecimal(m.getTolerance()).compareTo(TOL), 0);
        Assert.assertTrue(m.getMessage().startsWith("FAIL:") && m.getMessage().contains("tolerance")
            && m.getMessage().contains("inclusive"), m.getMessage());
    }

    @Test(groups = "compare", description = "One side null is a TYPE_MISMATCH, both null is equal")
    public void nulls() {
        Assert.assertTrue(ValueComparator.compareAmounts("TC", "f", null, null, TOL).isEmpty());
        Assert.assertEquals(ValueComparator.compareAmounts("TC", "f", BigDecimal.ONE, null, TOL)
            .orElseThrow().getMismatchType(), MismatchType.TYPE_MISMATCH);
    }
}

package com.vr.portfolioplanner.payload;

import com.vr.portfolioplanner.model.TestData;
import org.testng.Assert;
import org.testng.annotations.Test;

/** Rows with missing required input are INVALID_TEST_DATA: rejected before any request, no default invented. */
public class PayloadValidationTest {

    private static TestData growthSip() {
        TestData td = new TestData();
        td.setTestCaseId("TC_V"); td.setExecute("Y"); td.setDescription("d");
        td.setGoalType("GROWTH"); td.setTxnOptions("SIP"); td.setDurationType("y"); td.setInvestmentDuration(5);
        td.setMonthlyAmount(5000); td.setRiskProfileId(1); td.setAnnualIncomeRange(1);
        td.setApi1LabelId(1); td.setApi1UserId(1); td.setApi1AwareType("FRESH"); td.setApi1InvestorId(1);
        td.setApi2LabelId(1); td.setApi2UserId(1); td.setApi2InvestorId(1); td.setApi2NextFinancialYear(2028);
        return td;
    }

    @Test(groups = "payload", description = "A valid row builds for both APIs")
    public void validRowBuilds() {
        Assert.assertTrue(Api1JsonPayloadBuilder.build(growthSip()).contains("\"txn_options\":\"SIP\""));
        Assert.assertEquals(Api2FormDataPayloadBuilder.build(growthSip()).get("txn_options"), "SIP");
    }

    @Test(groups = "payload", description = "Blank txn_options on GROWTH → InvalidTestDataException naming txn_options; nothing defaulted")
    public void blankTxnOptions_isInvalid_notDefaulted() {
        TestData td = growthSip();
        td.setTxnOptions("");
        for (Runnable build : new Runnable[] {() -> Api1JsonPayloadBuilder.build(td), () -> Api2FormDataPayloadBuilder.build(td)}) {
            try { build.run(); Assert.fail("blank txn_options must not build"); }
            catch (InvalidTestDataException e) { Assert.assertEquals(e.getField(), "txn_options", e.getMessage()); }
        }
    }

    @Test(groups = "payload", description = "REGULAR-INCOME / TAX-SAVINGS rows legitimately have no txn_options (conditional field)")
    public void conditionalFieldNotRequiredForSpecialGoals() {
        TestData td = growthSip();
        td.setGoalType("TAX-SAVINGS"); td.setTxnOptions(""); td.setTaxSavingAmount(150000);
        String json = Api1JsonPayloadBuilder.build(td);
        Assert.assertFalse(json.contains("txn_options"));
        Assert.assertTrue(json.contains("\"tax_saving_amount\":150000"));
    }

    @Test(groups = "payload", description = "Zero/blank numeric inputs are invalid and name the offending field")
    public void zeroNumericFields() {
        TestData td = growthSip(); td.setMonthlyAmount(0);
        try { Api1JsonPayloadBuilder.build(td); Assert.fail(); }
        catch (InvalidTestDataException e) { Assert.assertEquals(e.getField(), "monthly_amount", e.getMessage()); }

        TestData t2 = growthSip(); t2.setApi2InvestorId(0);
        try { Api2FormDataPayloadBuilder.build(t2); Assert.fail(); }
        catch (InvalidTestDataException e) { Assert.assertEquals(e.getField(), "api2_investor_id", e.getMessage()); }
    }

    @Test(groups = "payload", description = "A row whose Excel cell could not be parsed carries its reason")
    public void unparsedCellFlag() {
        TestData td = growthSip();
        Assert.assertFalse(td.hasInvalidInput());
        td.setInvalidReason("Column 'monthly_amount' at Excel row 9 must be a whole number, got: 'abc'");
        Assert.assertTrue(td.hasInvalidInput());
    }
}

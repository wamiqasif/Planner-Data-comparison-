package com.vr.portfolioplanner.report;

import com.vr.portfolioplanner.altfund.AlternateFundAudit;
import com.vr.portfolioplanner.altfund.MatchType;
import com.vr.portfolioplanner.altfund.PairingStrategy;
import com.vr.portfolioplanner.client.ApiResponse;
import com.vr.portfolioplanner.client.LogSanitizer;
import com.vr.portfolioplanner.compare.ComparisonResult;
import com.vr.portfolioplanner.compare.Mismatch;
import com.vr.portfolioplanner.compare.MismatchType;
import com.vr.portfolioplanner.compare.ResponseComparator;
import com.vr.portfolioplanner.response.model.ExtractedResponse;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.testng.Assert;
import org.testng.annotations.Test;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Root-cause classification, unique-test-case summary counts, 5xx handling, secret redaction, diagnostics. */
public class RootCauseReportingTest {

    private static Mismatch mm(MismatchType t) {
        return Mismatch.builder("TC", t).fieldPath("f").api1Value("a").api2Value("b").message("m").build();
    }

    // ------------------------------------------------------------ classification

    @Test(groups = "reporting", description = "Primary root cause follows the documented priority; all causes are retained")
    public void classificationPriority() {
        Assert.assertEquals(RootCause.classify("PASS", List.of()), RootCause.NONE);
        Assert.assertEquals(RootCause.classify("ERROR", List.of()), RootCause.FRAMEWORK_ERROR);
        Assert.assertEquals(RootCause.classify("INVALID_TEST_DATA", List.of()), RootCause.INVALID_TEST_DATA);
        List<Mismatch> mixed = List.of(mm(MismatchType.BUSINESS_VALUE_MISMATCH),
            mm(MismatchType.ALTERNATE_FUND_PAIRING_AMBIGUOUS), mm(MismatchType.ALTERNATE_FUND_DATA_UNAVAILABLE));
        Assert.assertEquals(RootCause.classify("FAIL", mixed), RootCause.REQUIRED_DATA_NOT_AVAILABLE);
        Assert.assertEquals(RootCause.allOf("FAIL", mixed).size(), 3);
        Assert.assertEquals(RootCause.classify("FAIL", List.of(mm(MismatchType.API_EXECUTION_ERROR),
            mm(MismatchType.BUSINESS_VALUE_MISMATCH))), RootCause.API_EXECUTION_ERROR);
        Assert.assertEquals(RootCause.classify("FAIL", List.of(mm(MismatchType.ALTERNATE_FUND_REJECTED))),
            RootCause.ALTERNATE_FUND_REJECTED);
        Assert.assertEquals(RootCause.classify("FAIL", List.of(mm(MismatchType.EXTRA_FIELD), mm(MismatchType.COUNT_MISMATCH))),
            RootCause.BUSINESS_VALUE_MISMATCH);
    }

    @Test(groups = "reporting", description = "Informational mismatches (normalization, accepted alternate) never create a root cause")
    public void informationalMismatchesIgnored() {
        Assert.assertTrue(RootCause.allOf("PASS", List.of(mm(MismatchType.NORMALIZATION_DIFFERENCE),
            mm(MismatchType.ALTERNATE_FUND_MATCH))).isEmpty());
    }

    // ------------------------------------------------------------------ HTTP 5xx

    @Test(groups = "reporting", description = "API-1 HTTP 500 vs API-2 200 is ONE API_EXECUTION_ERROR (not also a status mismatch "
            + "plus an extraction failure), is never a PASS, and is classified as an execution error")
    public void http500_isSingleExecutionError() {
        ApiResponse r1 = ApiResponse.ofRaw("API-1", 500, "", 615, Map.of("X-Request-Id", "abc-123"), LocalDateTime.now());
        ApiResponse r2 = ApiResponse.ofRaw("API-2", 200, "{}", 400, Map.of(), LocalDateTime.now());
        ComparisonResult res = ResponseComparator.compare("TC_500", r1, r2,
            ExtractedResponse.failed("API-1", "Response body is null or empty"),
            ExtractedResponse.success("API-2", "true", null, "i", List.of(), List.of(), List.of()));

        Assert.assertTrue(res.isFailed());
        Assert.assertEquals(res.getFailingMismatchCount(), 1, "one root cause → one mismatch: " + res.getMismatches());
        Mismatch m = res.getMismatches().get(0);
        Assert.assertEquals(m.getMismatchType(), MismatchType.API_EXECUTION_ERROR);
        Assert.assertTrue(m.getMessage().contains("500") && m.getMessage().contains("SERVER_ERROR"), m.getMessage());
        Assert.assertEquals(RootCause.classify("FAIL", res.getMismatches()), RootCause.API_EXECUTION_ERROR);
        Assert.assertEquals(r1.getCorrelationId(), "abc-123");
    }

    @Test(groups = "reporting", description = "Both APIs returning the same 500 is still a failure (never hidden as equal)")
    public void bothServerErrors_stillFail() {
        ApiResponse r1 = ApiResponse.ofRaw("API-1", 500, "", 10, Map.of(), LocalDateTime.now());
        ApiResponse r2 = ApiResponse.ofRaw("API-2", 500, "", 10, Map.of(), LocalDateTime.now());
        ComparisonResult res = ResponseComparator.compare("TC", r1, r2,
            ExtractedResponse.failed("API-1", "empty"), ExtractedResponse.failed("API-2", "empty"));
        Assert.assertTrue(res.isFailed());
    }

    @Test(groups = "reporting", description = "401/403 is labelled an authentication failure, distinct from a 5xx")
    public void authFailure_isLabelled() {
        ApiResponse r1 = ApiResponse.ofRaw("API-1", 401, "{\"detail\":\"x\"}", 10, Map.of(), LocalDateTime.now());
        ApiResponse r2 = ApiResponse.ofRaw("API-2", 200, "{}", 10, Map.of(), LocalDateTime.now());
        ComparisonResult res = ResponseComparator.compare("TC", r1, r2,
            ExtractedResponse.failed("API-1", "x"),
            ExtractedResponse.success("API-2", "true", null, "i", List.of(), List.of(), List.of()));
        Assert.assertTrue(res.getMismatches().get(0).getMessage().contains("AUTHENTICATION_FAILURE"));
    }

    // -------------------------------------------------- redaction + diagnostics

    @Test(groups = "reporting", description = "Secrets in payloads, headers and bodies are redacted")
    public void sanitizerRedactsSecrets() {
        String jwt = "eyJhbGciOiJIUzI1NiJ9.eyJleHAiOjF9.c2lnbmF0dXJl";
        String out = LogSanitizer.redact("{\"user_id\":123,\"password\":\"hunter2\",\"access_token\":\"" + jwt + "\","
            + "\"Authorization\":\"Basic QWxhZGRpbjpvcGVu\"}\ncookie=sessionid=abc\nAuth-Token: T0K3N\nBearer " + jwt);
        for (String secret : new String[] {"hunter2", jwt, "QWxhZGRpbjpvcGVu", "sessionid=abc", "T0K3N"}) {
            Assert.assertFalse(out.contains(secret), "leaked " + secret + " in: " + out);
        }
        Assert.assertTrue(out.contains("\"user_id\":123"), "non-secret fields must survive");
        Map<String, String> h = new HashMap<>();
        h.put("Authorization", "Bearer abc.def.ghi"); h.put("Content-Type", "application/json");
        String hs = LogSanitizer.headers(h);
        Assert.assertFalse(hs.contains("abc.def.ghi"));
        Assert.assertTrue(hs.contains("application/json"));
        Assert.assertTrue(LogSanitizer.bounded("x".repeat(2000), 100).contains("truncated"));
    }

    @Test(groups = "reporting", description = "Diagnostics classify 5xx / auth / transport and record id, endpoint, status, duration, correlation id — sanitized")
    public void diagnosticsRecordSanitizedRow() throws Exception {
        ApiErrorDiagnostics.clear();
        Assert.assertEquals(ApiErrorDiagnostics.classify(ApiResponse.ofRaw("API-1", 200, "", 1, null, LocalDateTime.now())), null);
        Assert.assertEquals(ApiErrorDiagnostics.classify(ApiResponse.ofRaw("API-1", 404, "", 1, null, LocalDateTime.now())), null);
        Assert.assertEquals(ApiErrorDiagnostics.classify(ApiResponse.ofRaw("API-1", 503, "", 1, null, LocalDateTime.now())), "SERVER_ERROR");
        Assert.assertEquals(ApiErrorDiagnostics.classify(ApiResponse.ofRaw("API-1", 403, "", 1, null, LocalDateTime.now())), "AUTHENTICATION_FAILURE");
        Assert.assertEquals(ApiErrorDiagnostics.classify(ApiResponse.ofError("API-1", 5, new java.net.SocketTimeoutException("Read timed out"), LocalDateTime.now())), "TIMEOUT");

        ApiResponse r = ApiResponse.ofRaw("API-1", 500, "{\"error\":\"boom\",\"token\":\"S3CR3T\"}", 726,
            Map.of("x-request-id", "req-42"), LocalDateTime.now());
        ApiErrorDiagnostics.record("TC_03145", "https://host/api/v1/planner/funds-buy/generate",
            "{\"goal_type\":\"GROWTH\",\"password\":\"hunter2\"}", r);
        ApiErrorDiagnostics.record("TC_OK", "https://host/x", "{}", ApiResponse.ofRaw("API-1", 200, "", 1, null, LocalDateTime.now()));
        Assert.assertEquals(ApiErrorDiagnostics.size(), 1);

        Path file = Files.createTempFile("diag", ".csv");
        ApiErrorDiagnostics.write(file);
        String csv = Files.readString(file);
        Files.deleteIfExists(file);
        ApiErrorDiagnostics.clear();
        for (String must : new String[] {"TC_03145", "SERVER_ERROR", "/api/v1/planner/funds-buy/generate", "500", "726", "req-42", "GROWTH"}) {
            Assert.assertTrue(csv.contains(must), "missing " + must + " in " + csv);
        }
        Assert.assertFalse(csv.contains("hunter2") || csv.contains("S3CR3T"), "secret leaked into diagnostics: " + csv);
    }

    // ---------------------------------------------------- summary aggregation

    @Test(groups = "reporting", description = "Overall Summary counts UNIQUE test cases per root cause (a TC with 3 mismatch rows is 1 TC); "
            + "INVALID_TEST_DATA rows land in Data Gaps with field and corrective action")
    public void excelSummaryCountsUniqueTestCases() throws Exception {
        TestCaseResult pass = TestCaseResult.builder().testCaseId("TC_1").executionStatus("PASS").comparisonResult("PASS").build();
        TestCaseResult amb = TestCaseResult.builder().testCaseId("TC_2").executionStatus("FAIL").comparisonResult("FAIL")
            .mismatches(List.of(mm(MismatchType.ALTERNATE_FUND_PAIRING_AMBIGUOUS), mm(MismatchType.ALTERNATE_FUND_PAIRING_AMBIGUOUS),
                mm(MismatchType.ALTERNATE_FUND_PAIRING_AMBIGUOUS)))
            .mismatchCount(3)
            .alternateFundAudits(List.of(AlternateFundAudit.builder("TC_2").matchType(MatchType.PAIRING_AMBIGUOUS)
                .finalResult("PAIRING_AMBIGUOUS").gap("API-1/API-2", "category_name", "Pairing", "ask owner").build()))
            .build();
        TestCaseResult bad = TestCaseResult.builder().testCaseId("TC_3").invalidTestData("txn_options", "required field 'txn_options' is blank").build();
        TestCaseResult http = TestCaseResult.builder().testCaseId("TC_4").executionStatus("FAIL").comparisonResult("FAIL")
            .mismatches(List.of(mm(MismatchType.API_EXECUTION_ERROR))).mismatchCount(1).build();

        Path file = Files.createTempFile("result", ".xlsx");
        ExcelResultWriter.write(List.of(pass, amb, bad, http), file);
        Map<String, String> overall = new HashMap<>();
        List<String> gapRows = new java.util.ArrayList<>();
        List<String> summaryHeader = new java.util.ArrayList<>();
        try (InputStream in = Files.newInputStream(file); XSSFWorkbook wb = new XSSFWorkbook(in)) {
            for (Row r : wb.getSheet("Overall Summary")) overall.put(r.getCell(0).getStringCellValue().trim(), r.getCell(1).getStringCellValue());
            Sheet gaps = wb.getSheet("Data Gaps");
            for (Row r : gaps) {
                StringBuilder sb = new StringBuilder();
                r.forEach(c -> sb.append(c.toString()).append('|'));
                gapRows.add(sb.toString());
            }
            wb.getSheet("Summary").getRow(0).forEach(c -> summaryHeader.add(c.getStringCellValue()));
        }
        Files.deleteIfExists(file);

        Assert.assertEquals(overall.get("Total Test Cases"), "4");
        Assert.assertEquals(overall.get("PAIRING_AMBIGUOUS"), "1", "3 mismatch rows but ONE test case");
        Assert.assertEquals(overall.get("Total Mismatch ROWS (not test cases)"), "4");
        Assert.assertEquals(overall.get("API_EXECUTION_ERROR"), "1");
        Assert.assertEquals(overall.get("INVALID_TEST_DATA"), "1");
        Assert.assertEquals(overall.get("Invalid Test Data (not executed)"), "1");
        Assert.assertEquals(overall.get("Test cases with a data gap (unique TCs)"), "2");
        Assert.assertTrue(summaryHeader.containsAll(List.of("Root_Cause", "Pairing_Summary")));
        Assert.assertTrue(gapRows.get(0).contains("Corrective_Action") && gapRows.get(0).contains("Gap_Field"));
        Assert.assertTrue(gapRows.stream().anyMatch(g -> g.contains("TC_3") && g.contains("txn_options") && g.contains("Correct the Excel row")), gapRows.toString());
    }

    @Test(groups = "reporting", description = "Pairing summary shows strategy counts and both plan IDs for each pair")
    public void pairingSummaryListsStrategiesAndPlanIds() {
        AlternateFundAudit a = AlternateFundAudit.builder("TC").api2Plan("O1", "o").api1Plan("R1", "r")
            .matchType(MatchType.ALTERNATE_MATCH).pairingStrategy(PairingStrategy.CATEGORY_MATCH).finalResult("PASS").build();
        TestCaseResult r = TestCaseResult.builder().testCaseId("TC").executionStatus("PASS").matchedFundCount(5)
            .alternateFundAudits(List.of(a)).build();
        String s = ExcelResultWriter.pairingSummary(r);
        Assert.assertTrue(s.contains("DIRECT_MATCH=4") && s.contains("CATEGORY_MATCH=1") && s.contains("O1→R1 PASS")
            && s.contains("SERIAL_FALLBACK=0"), s);
    }
}

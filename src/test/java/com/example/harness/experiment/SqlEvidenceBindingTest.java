package com.example.harness.experiment;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;

class SqlEvidenceBindingTest {
    private final SqlEvidenceBinding checker = new SqlEvidenceBinding();
    private final List<ExperimentAgentRuntime.SqlEvidence> rows = List.of(new ExperimentAgentRuntime.SqlEvidence("sql-1", "{\"sql\":\"SELECT ...\"}", "{\"rows\":[{\"total_orders\":21,\"amount\":\"1.235\"}]}"));
    @Test void matchingCellIsNotAnAutomaticBusinessPass() {
        assertEquals("REVIEW_REQUIRED", checker.check("订单总数: 21", rows, new SqlEvidenceBinding.Claim("订单总数: 21", "sql-1", "total_orders", 0, "21", null)).status());
    }
    @Test void rejectsMismatchAndDoesNotAcceptUnrelatedNumbers() {
        assertEquals("FAILED", checker.check("订单总数: 20", rows, new SqlEvidenceBinding.Claim("订单总数: 20", "sql-1", "total_orders", 0, "20", null)).status());
        assertEquals("REVIEW_REQUIRED", checker.check("订单总数未知，其他数字21", rows, new SqlEvidenceBinding.Claim("订单总数: 21", "sql-1", "total_orders", 0, "21", null)).status());
        assertEquals("REVIEW_REQUIRED", checker.check("订单总数: 21", rows, new SqlEvidenceBinding.Claim("订单总数: 21", "missing", "total_orders", 0, "21", null)).status());
    }
    @Test void decimalsUseExplicitHalfUpWithoutImplicitPercentConversion() {
        assertEquals("REVIEW_REQUIRED", checker.check("金额1.24", rows, new SqlEvidenceBinding.Claim("金额1.24", "sql-1", "amount", 0, "1.24", 2)).status());
        assertEquals("FAILED", checker.check("比例124%", rows, new SqlEvidenceBinding.Claim("比例124%", "sql-1", "amount", 0, "124", 0)).status());
    }
    @Test void onlyExplicitTotalsProduceCandidates() {
        assertEquals(1, checker.orderTotalCandidates("订单总数: 21\n其他数字 12", rows).size());
        assertEquals(0, checker.orderTotalCandidates("其他数字 21", rows).size());
        assertEquals("REVIEW_REQUIRED", checker.orderTotalCandidates("订单总数: 21", List.of()).get(0).status());
    }
    @Test void statusCandidatesBindByGroupAndNeverPassOnNumericCoincidence() {
        var evidence = List.of(new ExperimentAgentRuntime.SqlEvidence("s", "{}", "{\"rows\":[{\"status\":1,\"order_count\":2}]}"));
        assertEquals("REVIEW_REQUIRED", checker.orderStatusCandidates("| 1 | 未支付 | 2 |", evidence).get(0).status());
        assertEquals("FAILED", checker.orderStatusCandidates("| 1 | 未支付 | 3 |", evidence).get(0).status());
        assertEquals("REVIEW_REQUIRED", checker.orderStatusCandidates("| 2 | 已支付 | 2 |", evidence).get(0).status());
    }
}

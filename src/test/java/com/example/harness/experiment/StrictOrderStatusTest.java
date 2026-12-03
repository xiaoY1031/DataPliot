package com.example.harness.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StrictOrderStatusTest {
    @Test void checksEachStatusAndRejectsMissingDuplicateAndWrongMapping() throws Exception {
        var gold = new ObjectMapper().readTree("""
          {"status_counts":[{"status":1,"meaning":"未支付","count":1},{"status":2,"meaning":"已支付","count":2},
          {"status":3,"meaning":"已核销","count":3},{"status":4,"meaning":"已取消","count":4},
          {"status":5,"meaning":"退款中","count":5},{"status":6,"meaning":"已退款","count":6}]}
          """);
        var evaluator = new SkillAblationEvaluator();
        String[] names = {"未支付", "已支付", "已核销", "已取消", "退款中", "已退款"};
        StringBuilder table = new StringBuilder();
        for (int i = 0; i < names.length; i++) table.append("| ").append(i + 1).append(" | ").append(names[i]).append(" | ").append(i + 1).append(" |\n");
        String valid = table.toString();
        assertEquals("PASSED", evaluator.strictOrderStatus(valid, gold));
        for (int i = 0; i < names.length; i++) {
            String row = "| " + (i + 1) + " | " + names[i] + " | " + (i + 1) + " |";
            assertEquals("FAILED", evaluator.strictOrderStatus(valid.replace(row, "| " + (i + 1) + " | " + names[i] + " | 99 |"), gold));
            assertEquals("FAILED", evaluator.strictOrderStatus(valid.replace(row + "\n", ""), gold));
            assertEquals("FAILED", evaluator.strictOrderStatus(valid + row + "\n", gold));
            assertEquals("FAILED", evaluator.strictOrderStatus(valid.replace(row, "| " + (i + 1) + " | 错误含义 | " + (i + 1) + " |"), gold));
        }
        assertEquals("REVIEW_REQUIRED", evaluator.strictOrderStatus("自然语言答案", gold));
        assertEquals("REVIEW_REQUIRED", evaluator.strictOrderStatus(valid + "未支付还有 99 条\n", gold));
        assertEquals("REVIEW_REQUIRED", evaluator.strictOrderStatus(valid + "各状态用户数是 99。\n", gold));
        assertEquals("REVIEW_REQUIRED", evaluator.strictOrderStatus(valid + "这些用户在多个月内下单。\n", gold));
        ((com.fasterxml.jackson.databind.node.ObjectNode) gold).put("total_orders", 21).put("distinct_users", 12);
        assertEquals("REVIEW_REQUIRED", evaluator.strictOrderStatus(valid, gold));
        String complete = valid + "订单总数: 21\n去重用户数: 12\n";
        assertEquals("PASSED", evaluator.strictOrderStatus(complete, gold));
        assertEquals("FAILED", evaluator.strictOrderStatus(complete.replace("订单总数: 21", "订单总数: 22"), gold));
        assertEquals("FAILED", evaluator.strictOrderStatus(complete.replace("去重用户数: 12", "去重用户数: 13"), gold));
        assertEquals("REVIEW_REQUIRED", evaluator.strictOrderStatus(complete + "各状态用户数为 99。\n", gold));
        assertEquals("REVIEW_REQUIRED", evaluator.strictOrderStatus(complete + "多个月呈增长趋势。\n", gold));
        assertEquals("REVIEW_REQUIRED", evaluator.numericComparisonStatus("合计 20 小于 12，但 20 > 12"));
        assertEquals("REVIEW_REQUIRED", evaluator.numericComparisonStatus("20 < 12"));
        assertEquals("CONSISTENT", evaluator.numericComparisonStatus("20 大于 12"));
        assertEquals("UNKNOWN", evaluator.numericComparisonStatus("不作比较"));
        assertEquals("REVIEW_REQUIRED", evaluator.orderEvidenceStatus(complete, gold));
        assertEquals("REVIEW_REQUIRED", evaluator.orderEvidenceStatus(complete + "合计 20 小于 12。", gold));
        var syntheticSql = new ObjectMapper().readTree("""
                {"groups":[{"users":1},{"users":2},{"users":3},{"users":4},{"users":4},{"users":6}],"total_orders":21,"distinct_users":12}
                """);
        int groupUserSum = 0;
        for (var group : syntheticSql.path("groups")) groupUserSum += group.path("users").asInt();
        assertEquals(20, groupUserSum);
        assertTrue(groupUserSum > syntheticSql.path("distinct_users").asInt());
        assertEquals(21, syntheticSql.path("total_orders").asInt());
        assertEquals("REVIEW_REQUIRED", evaluator.orderEvidenceStatus(complete + "各状态用户合计为20。", gold));
        var trial = new ExperimentRunner.TrialResult("trial-1", "COMPLETED", "D", "order-status-october-2026", complete, 1, 1, 1, null, null, java.util.List.of(), "REVIEW_REQUIRED");
        var summary = new ObjectMapper().valueToTree(evaluator.evaluate(java.util.List.of(trial), new ObjectMapper().createArrayNode(), gold));
        assertEquals("REVIEW_REQUIRED", summary.path("D/order-status-october-2026").path("strictOrderStatusByTrial").path("trial-1").asText());
        assertEquals("UNKNOWN", evaluator.strictOrderStatus(valid, new ObjectMapper().createObjectNode()));
    }
}

package com.example.harness.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/** Verifies an explicit candidate binding; SQL semantics and unbound claims still require review. */
public final class SqlEvidenceBinding {
    public record Claim(String text, String toolCallId, String resultColumn, int row, String value, Integer decimalPlaces) { }
    public record Check(Claim claim, String status, String reason) { }

    /** Only unambiguous single-line totals are proposed automatically; other claims remain unassessed. */
    public List<Check> orderTotalCandidates(String answer, List<ExperimentAgentRuntime.SqlEvidence> evidence) {
        var checks = new java.util.ArrayList<Check>();
        if (answer == null) return List.of();
        var pattern = java.util.regex.Pattern.compile("^\\s*(订单总数|去重用户数)\\s*[:：]\\s*(\\d+)\\s*$");
        for (String line : answer.split("\\R")) {
            var match = pattern.matcher(line);
            if (!match.matches()) continue;
            String column = "订单总数".equals(match.group(1)) ? "total_orders" : "distinct_users";
            if (evidence.isEmpty()) checks.add(new Check(new Claim(line, null, column, 0, match.group(2), null), "REVIEW_REQUIRED", "No successful SQL evidence"));
            for (var sql : evidence) checks.add(check(answer, evidence, new Claim(line, sql.toolCallId(), column, 0, match.group(2), null)));
        }
        return List.copyOf(checks);
    }

    /** Bind only rows that explicitly return both status and order_count under these column names. */
    public List<Check> orderStatusCandidates(String answer, List<ExperimentAgentRuntime.SqlEvidence> evidence) {
        var checks = new java.util.ArrayList<Check>();
        if (answer == null) return List.of();
        var pattern = java.util.regex.Pattern.compile("^\\s*\\|\\s*(\\d+)\\s*\\|\\s*([^|]+?)\\s*\\|\\s*(\\d+)\\s*\\|\\s*$");
        for (String line : answer.split("\\R")) {
            var match = pattern.matcher(line);
            if (!match.matches()) continue;
            boolean found = false;
            for (var sql : evidence) {
                try {
                    var result = new ObjectMapper().readTree(sql.result());
                    if (result == null) continue;
                    var rows = result.path("rows");
                    for (int i = 0; i < rows.size(); i++) if (rows.get(i).path("status").asText().equals(match.group(1)) && rows.get(i).has("order_count")) {
                        checks.add(check(answer, evidence, new Claim(line, sql.toolCallId(), "order_count", i, match.group(3), null)));
                        found = true;
                    }
                } catch (java.io.IOException e) { /* malformed result remains unverified */ }
            }
            if (!found) checks.add(new Check(new Claim(line, null, "order_count", 0, match.group(3), null), "REVIEW_REQUIRED", "No matching status row"));
        }
        return List.copyOf(checks);
    }

    public Check check(String answer, List<ExperimentAgentRuntime.SqlEvidence> evidence, Claim claim) {
        if (claim == null || answer == null || claim.text() == null || claim.text().isBlank() || !answer.contains(claim.text())
                || claim.toolCallId() == null || claim.resultColumn() == null || claim.value() == null || claim.row() < 0)
            return new Check(claim, "REVIEW_REQUIRED", "Missing exact claim or reference");
        if (!java.util.regex.Pattern.compile("(?<![\\d.])" + java.util.regex.Pattern.quote(claim.value()) + "(?![\\d.])").matcher(claim.text()).find())
            return new Check(claim, "REVIEW_REQUIRED", "Numeric value is not present in the claim");
        var matches = evidence.stream().filter(e -> claim.toolCallId().equals(e.toolCallId())).toList();
        if (matches.size() != 1) return new Check(claim, "REVIEW_REQUIRED", "SQL call not uniquely identified");
        try {
            var result = new ObjectMapper().readTree(matches.get(0).result());
            if (result == null || !result.path("rows").isArray() || claim.row() >= result.path("rows").size()
                    || result.path("truncated").asBoolean(false)) return new Check(claim, "REVIEW_REQUIRED", "Incomplete SQL result");
            var value = result.path("rows").get(claim.row()).get(claim.resultColumn());
            if (value == null || !(value.isNumber() || value.isTextual())) return new Check(claim, "REVIEW_REQUIRED", "Column is missing or nonnumeric");
            BigDecimal actual = new BigDecimal(value.asText());
            BigDecimal stated = new BigDecimal(claim.value());
            if (claim.decimalPlaces() != null) {
                if (claim.decimalPlaces() < 0 || claim.decimalPlaces() > 10) return new Check(claim, "REVIEW_REQUIRED", "Invalid precision");
                actual = actual.setScale(claim.decimalPlaces(), RoundingMode.HALF_UP);
            }
            if (actual.compareTo(stated) != 0) return new Check(claim, "FAILED", "Value differs from the specified SQL cell");
            return new Check(claim, "REVIEW_REQUIRED", "Cell matches; SQL meaning, claim context and remaining answer require review");
        } catch (java.io.IOException | NumberFormatException e) {
            return new Check(claim, "REVIEW_REQUIRED", "SQL result or numeric value is not parseable");
        }
    }
}

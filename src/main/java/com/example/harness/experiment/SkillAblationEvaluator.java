package com.example.harness.experiment;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reports observable counts and explicitly leaves semantic measures unassessed. */
public final class SkillAblationEvaluator {
    /** Detect only explicit numeric comparisons; lack of a match is not proof of consistency. */
    public String numericComparisonStatus(String answer) {
        if (answer == null || answer.isBlank()) return "UNKNOWN";
        var pattern = java.util.regex.Pattern.compile("(?<![\\d.])(-?\\d+(?:\\.\\d+)?)\\s*(小于|大于|少于|多于|≤|≥|<|>)\\s*(-?\\d+(?:\\.\\d+)?)(?![\\d.])");
        var match = pattern.matcher(answer);
        boolean found = false;
        while (match.find()) {
            found = true;
            int cmp = new java.math.BigDecimal(match.group(1)).compareTo(new java.math.BigDecimal(match.group(3)));
            boolean correct = switch (match.group(2)) {
                case "小于", "少于", "<" -> cmp < 0;
                case "大于", "多于", ">" -> cmp > 0;
                case "≤" -> cmp <= 0;
                case "≥" -> cmp >= 0;
                default -> false;
            };
            if (!correct) return "REVIEW_REQUIRED";
        }
        return found ? "CONSISTENT" : "UNKNOWN";
    }

    /** Gold checks alone do not prove that a model's numbers were obtained from SQL. */
    public String orderEvidenceStatus(String answer, com.fasterxml.jackson.databind.JsonNode gold) {
        String core = strictOrderStatus(answer, gold);
        if ("REVIEW_REQUIRED".equals(numericComparisonStatus(answer))) return "REVIEW_REQUIRED";
        return "PASSED".equals(core) ? "REVIEW_REQUIRED" : core;
    }
    /** Strictly checks unambiguous Markdown rows: | status code | meaning | count |.
     * Other answer formats require review; no semantic interpretation is inferred. */
    public String strictOrderStatus(String answer, com.fasterxml.jackson.databind.JsonNode gold) {
        var expected = new java.util.HashMap<Integer, Map.Entry<String, Integer>>();
        var counts = gold.path("status_counts");
        if (!counts.isArray() || counts.isEmpty()) return "UNKNOWN";
        for (var row : counts) {
            if (!row.path("status").canConvertToInt() || !row.path("meaning").isTextual() || !row.path("count").canConvertToInt()) return "UNKNOWN";
            if (expected.put(row.path("status").intValue(), Map.entry(row.path("meaning").textValue(), row.path("count").intValue())) != null) return "UNKNOWN";
        }
        if (answer == null || answer.isBlank()) return "REVIEW_REQUIRED";
        var pattern = java.util.regex.Pattern.compile("^\\s*\\|\\s*(\\d+)\\s*\\|\\s*([^|]+?)\\s*\\|\\s*(\\d+)\\s*\\|\\s*$");
        var numericRow = java.util.regex.Pattern.compile("^\\s*\\|\\s*\\d+\\s*\\|.*$");
        var seen = new java.util.HashSet<Integer>();
        boolean malformed = false;
        boolean extraClaims = false;
        boolean sawTotal = false, sawUsers = false;
        for (String line : answer.split("\\R")) {
            var match = pattern.matcher(line);
            if (!match.matches()) {
                var total = java.util.regex.Pattern.compile("^\\s*订单总数\\s*[:：]\\s*(\\d+)\\s*$").matcher(line);
                var users = java.util.regex.Pattern.compile("^\\s*去重用户数\\s*[:：]\\s*(\\d+)\\s*$").matcher(line);
                if (total.matches() && gold.path("total_orders").canConvertToInt()) {
                    if (sawTotal || !total.group(1).equals(gold.path("total_orders").asText())) return "FAILED";
                    sawTotal = true; continue;
                }
                if (users.matches() && gold.path("distinct_users").canConvertToInt()) {
                    if (sawUsers || !users.group(1).equals(gold.path("distinct_users").asText())) return "FAILED";
                    sawUsers = true; continue;
                }
                if (numericRow.matcher(line).matches() || expected.values().stream().anyMatch(v -> line.contains(v.getKey()))) malformed = true;
                if (!line.isBlank()) extraClaims = true;
                continue;
            }
            try {
                int code = Integer.parseInt(match.group(1));
                int count = Integer.parseInt(match.group(3));
                var value = expected.get(code);
                if (value == null || !seen.add(code) || !value.getKey().equals(match.group(2).trim()) || value.getValue() != count) return "FAILED";
            } catch (NumberFormatException e) { return "FAILED"; }
        }
        if (malformed || seen.isEmpty() || extraClaims) return "REVIEW_REQUIRED";
        if ((gold.has("total_orders") && !sawTotal) || (gold.has("distinct_users") && !sawUsers)) return "REVIEW_REQUIRED";
        return seen.size() == expected.size() ? "PASSED" : "FAILED";
    }

    public Map<String, Object> evaluate(List<ExperimentRunner.TrialResult> trials, com.fasterxml.jackson.databind.JsonNode v1,
            com.fasterxml.jackson.databind.JsonNode orderGold) {
        Map<String, Object> result = evaluate(trials, v1);
        result.forEach((key, value) -> {
            var selected = trials.stream().filter(t -> t.caseId().equals("order-status-october-2026") && (t.group() + "/" + t.caseId()).equals(key)).toList();
            if (selected.isEmpty()) return;
            Map<String, String> trialStatuses = new LinkedHashMap<>();
            selected.forEach(t -> trialStatuses.put(t.trialId(), "D".equals(t.group())
                    ? (t.answerStatus() == null ? orderEvidenceStatus(t.answer(), orderGold) : t.answerStatus())
                    : strictOrderStatus(t.answer(), orderGold)));
            long pass = trialStatuses.values().stream().filter("PASSED"::equals).count();
            long fail = trialStatuses.values().stream().filter("FAILED"::equals).count();
            @SuppressWarnings("unchecked") var stratum = (Map<String, Object>) value;
            @SuppressWarnings("unchecked") var measures = (Map<String, Object>) stratum.get("measures");
            stratum.put("strictOrderStatusByTrial", trialStatuses);
            String status = pass + fail > 0 ? "DETERMINISTIC" : trialStatuses.containsValue("UNKNOWN") ? "UNKNOWN" : "REVIEW_REQUIRED";
            measures.put("Strict Order Status", measure(status, pass + fail == 0 ? null : pass, selected.size(), pass + fail));
        });
        return result;
    }
    public Map<String, Object> evaluate(List<ExperimentRunner.TrialResult> trials, com.fasterxml.jackson.databind.JsonNode v1) {
        Map<String, Object> result = evaluate(trials);
        Map<String, String> statuses = new java.util.HashMap<>();
        for (var item : v1) {
            String status = item.path("status").asText();
            if (status.equals("NEEDS_MANUAL_REVIEW")) {
                boolean unknown = false;
                for (var assertion : item.path("assertions")) if (assertion.path("status").asText().equals("UNVERIFIABLE")) unknown = true;
                status = unknown ? "UNKNOWN" : "REVIEW_REQUIRED";
            }
            statuses.put(item.path("trialId").asText(), status);
        }
        result.forEach((key, value) -> {
            @SuppressWarnings("unchecked") var stratum = (Map<String, Object>) value;
            @SuppressWarnings("unchecked") var measures = (Map<String, Object>) stratum.get("measures");
            var selected = trials.stream().filter(t -> (t.group() + "/" + t.caseId()).equals(key)).toList();
            long pass = selected.stream().filter(t -> "PASSED".equals(statuses.get(t.trialId()))).count();
            long fail = selected.stream().filter(t -> "FAILED".equals(statuses.get(t.trialId()))).count();
            long unknown = selected.stream().filter(t -> !statuses.containsKey(t.trialId()) || "UNKNOWN".equals(statuses.get(t.trialId()))).count();
            measures.put("V1.1 Answer Assertions", measure(pass + fail == 0 ? "REVIEW_REQUIRED" : "DETERMINISTIC", pass, selected.size(), pass + fail));
            stratum.put("v1StatusCounts", Map.of("PASS", pass, "FAIL", fail, "UNKNOWN", unknown, "REVIEW_REQUIRED", selected.size() - pass - fail - unknown));
        });
        return result;
    }
    public Map<String, Object> evaluate(List<ExperimentRunner.TrialResult> trials) {
        Map<String, Object> strata = new LinkedHashMap<>();
        for (var trial : trials) {
            String key = trial.group() + "/" + trial.caseId();
            @SuppressWarnings("unchecked")
            List<ExperimentRunner.TrialResult> values = (List<ExperimentRunner.TrialResult>) strata.computeIfAbsent(key, k -> new java.util.ArrayList<ExperimentRunner.TrialResult>());
            values.add(trial);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        strata.forEach((key, value) -> {
            @SuppressWarnings("unchecked") var values = (List<ExperimentRunner.TrialResult>) value;
            Map<String, Object> metrics = new LinkedHashMap<>();
            metrics.put("trials", values.size());
            metrics.put("toolCalls", values.stream().mapToLong(t -> t.toolEvents().size()).sum());
            metrics.put("failedToolCalls", values.stream().flatMap(t -> t.toolEvents().stream()).filter(e -> !e.success()).count());
            metrics.put("wallTimeMs", values.stream().mapToLong(ExperimentRunner.TrialResult::wallTimeMs).sum());
            metrics.put("promptTokens", usage(values.stream().map(ExperimentRunner.TrialResult::promptTokens).toList()));
            metrics.put("completionTokens", usage(values.stream().map(ExperimentRunner.TrialResult::completionTokens).toList()));
            metrics.put("reasoningTokens", usage(values.stream().map(ExperimentRunner.TrialResult::reasoningTokens).toList()));
            metrics.put("cacheTokens", usage(values.stream().map(ExperimentRunner.TrialResult::cacheTokens).toList()));
            metrics.put("semanticEvaluation", "NOT_EVALUATED");
            Map<String, Object> measures = new LinkedHashMap<>();
            int n = values.size();
            for (String name : List.of("Task Success Rate", "Calculation Accuracy", "Evidence Accuracy", "Business Understanding", "Unsupported Claims", "Skill Adoption Rate", "Skill Utilization", "Unnecessary Load Rate", "Irrelevant Exploration", "Exploration Coverage")) {
                measures.put(name, measure("REVIEW_REQUIRED", null, n, 0));
            }
            measures.put("Skill Discovery Rate", measure("UNKNOWN", null, n, 0));
            measures.put("Skill Overhead", measure("UNKNOWN", null, n, 0));
            measures.put("Tool Calls", measure("DETERMINISTIC", values.stream().mapToLong(t -> t.toolEvents().size()).sum(), n, n));
            measures.put("Failed Tool Calls", measure("DETERMINISTIC", values.stream().flatMap(t -> t.toolEvents().stream()).filter(e -> !e.success()).count(), n, n));
            measures.put("Wall Time", measure("DETERMINISTIC", values.stream().mapToLong(ExperimentRunner.TrialResult::wallTimeMs).sum(), n, n));
            boolean loadApplicable = values.get(0).group().equals("B") || values.get(0).group().equals("D");
            measures.put("Skill Load Rate", loadApplicable ? measure("DETERMINISTIC", values.stream().filter(t -> t.toolEvents().stream().anyMatch(e -> e.name().equals("load_skill") && e.success())).count(), n, n) : measure("NOT_APPLICABLE", null, 0, 0));
            measures.put("Duplicate SQL", duplicateSql(values));
            for (String token : List.of("promptTokens", "completionTokens", "reasoningTokens", "cacheTokens")) {
                @SuppressWarnings("unchecked") Map<String, Object> u = (Map<String, Object>) metrics.get(token);
                long known = (Long) u.get("knownCount");
                measures.put(token, measure(known == 0 ? "UNKNOWN" : "DETERMINISTIC", (Number) u.get("sum"), n, known));
            }
            metrics.put("measures", measures);
            result.put(key, metrics);
        });
        return result;
    }

    private Map<String, Object> duplicateSql(List<ExperimentRunner.TrialResult> trials) {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        long duplicates = 0;
        long valid = 0;
        for (var trial : trials) {
            var seen = new java.util.HashSet<String>();
            boolean complete = true;
            long trialDuplicates = 0;
            for (var event : trial.toolEvents()) {
                if (!event.name().equals("execute_readonly_sql")) continue;
                try {
                    var sql = mapper.readTree(event.arguments()).path("sql");
                    if (!sql.isTextual()) { complete = false; continue; }
                    if (!seen.add(sql.asText().trim())) trialDuplicates++;
                } catch (java.io.IOException | IllegalArgumentException e) { complete = false; }
            }
            if (complete) { valid++; duplicates += trialDuplicates; }
        }
        return measure(valid == 0 ? "UNKNOWN" : "DETERMINISTIC", valid == 0 ? null : duplicates, trials.size(), valid);
    }

    private Map<String, Object> measure(String status, Number numerator, long denominator, long validSamples) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status); m.put("numerator", numerator); m.put("denominator", denominator); m.put("validSamples", validSamples);
        return m;
    }

    private Map<String, Object> usage(List<Integer> values) {
        long known = values.stream().filter(v -> v != null && v >= 0).count();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("knownCount", known);
        result.put("unknownCount", values.size() - known);
        result.put("sum", known == 0 ? null : values.stream().filter(v -> v != null && v >= 0).mapToLong(Integer::longValue).sum());
        return result;
    }
}

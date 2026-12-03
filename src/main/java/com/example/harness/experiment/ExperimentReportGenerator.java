package com.example.harness.experiment;

import java.util.Map;

public final class ExperimentReportGenerator {
    public String generate(Map<String, Object> summary, int count) {
        StringBuilder out = new StringBuilder("# Synthetic Mock Pilot\n\nTrials: ").append(count)
                .append(". Results are synthetic and do not measure real model performance.\n\n")
                .append("Order-status business mapping: GOLD_PENDING. UNKNOWN is not zero. REVIEW_REQUIRED requires human assessment.\n\n");
        summary.forEach((stratum, value) -> {
            @SuppressWarnings("unchecked") var metrics = (Map<String, Object>) value;
            @SuppressWarnings("unchecked") var measures = (Map<String, Object>) metrics.get("measures");
            out.append("## ").append(stratum).append("\n\n| Metric | Status | Numerator | Denominator | Valid samples |\n| --- | --- | ---: | ---: | ---: |\n");
            measures.forEach((name, data) -> {
                @SuppressWarnings("unchecked") var m = (Map<String, Object>) data;
                out.append("| ").append(name).append(" | ").append(m.get("status")).append(" | ")
                        .append(m.get("numerator") == null ? "UNKNOWN" : m.get("numerator")).append(" | ")
                        .append(m.get("denominator")).append(" | ").append(m.get("validSamples")).append(" |\n");
            });
            out.append('\n');
        });
        return out.toString();
    }
}

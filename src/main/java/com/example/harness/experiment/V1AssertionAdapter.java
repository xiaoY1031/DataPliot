package com.example.harness.experiment;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Executes the original assertions as-is, with JSON input on stdin. */
public final class V1AssertionAdapter {
    public JsonNode evaluate(List<ExperimentRunner.TrialResult> trials) throws IOException, InterruptedException {
        return evaluate(trials, java.nio.file.Path.of("evaluation/cases.json"));
    }
    public JsonNode evaluate(List<ExperimentRunner.TrialResult> trials, java.nio.file.Path casesPath) throws IOException, InterruptedException {
        var mapper = new ObjectMapper();
        if (trials.isEmpty()) return mapper.createArrayNode();
        var process = new ProcessBuilder("pwsh", "-NoProfile", "-NonInteractive", "-File", "scripts/evaluation/Invoke-ExperimentAssertions.ps1", "-CasesPath", casesPath.toAbsolutePath().toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (var in = process.getOutputStream()) { in.write(mapper.writeValueAsBytes(Map.of("trials", trials))); }
        byte[] output = process.getInputStream().readAllBytes();
        if (!process.waitFor(90, TimeUnit.SECONDS)) { process.destroyForcibly(); throw new IOException("V1 evaluator timed out"); }
        if (process.exitValue() != 0) throw new IOException("V1 evaluator failed");
        JsonNode result = mapper.readTree(new String(output, StandardCharsets.UTF_8));
        if (result == null || !result.isArray() || result.size() != trials.size()) throw new IOException("V1 evaluator returned an invalid result");
        return result;
    }
}

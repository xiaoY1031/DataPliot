package com.example.harness.experiment;

import java.util.List;
import java.util.Map;

public record ExperimentManifest(String schemaVersion, String runId, String mode, long scheduleSeed,
        int repeats, List<String> cases, List<String> groups, Map<String, String> toolSchemaSha256,
        Map<String, String> inputSha256, String goldStatus, List<ExperimentRunner.TrialSpec> schedule) { }

package com.example.harness.experiment.readiness;

import java.util.List;
import java.util.Map;

/** This validation does not enable production transport or read credentials. */
public final class ReadinessGate {
    public record Configuration(boolean realSelected, boolean explicitlyAuthorized, String apiKeyEnvironmentName,
            boolean credentialAvailable, boolean encryptionKeyAvailable, String keyId, int retentionDays,
            BudgetLimits budget, boolean manifestVerified, boolean dataSourceAuthorized,
            List<String> cases, Map<String, String> goldStatus) { }
    public void validate(Configuration config) {
        if (config == null || !config.realSelected() || !config.explicitlyAuthorized()) throw new IllegalStateException("Explicit real mode and authorization required");
        if (config.apiKeyEnvironmentName() == null || !config.apiKeyEnvironmentName().matches("[A-Z][A-Z0-9_]*") || !config.credentialAvailable()) throw new IllegalStateException("Credential configuration missing");
        if (!config.encryptionKeyAvailable() || config.keyId() == null || config.keyId().isBlank() || config.retentionDays() < 1) throw new IllegalStateException("Snapshot protection missing");
        if (config.budget() == null || !config.manifestVerified() || !config.dataSourceAuthorized()) throw new IllegalStateException("Budget, manifest, and data authorization required");
        if (config.cases() == null || config.cases().isEmpty() || config.goldStatus() == null) throw new IllegalStateException("Explicit cases and Gold status required");
        for (String caseId : config.cases()) if (!"VERIFIED".equals(config.goldStatus().get(caseId))) throw new IllegalStateException("Case Gold is not verified: " + caseId);
    }
}

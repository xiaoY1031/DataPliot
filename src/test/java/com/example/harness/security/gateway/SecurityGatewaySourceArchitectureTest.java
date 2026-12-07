package com.example.harness.security.gateway;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SecurityGatewaySourceArchitectureTest {

    private static final Path PRODUCTION_SOURCE_ROOT = Path.of("src/main/java")
            .toAbsolutePath()
            .normalize();
    private static final String GATEWAY_SOURCE = "DefaultSecurityGateway.java";

    @Test
    void gatewayAcquiresPolicySnapshotOnlyOnce() throws IOException {
        Path gateway = findProductionSource(GATEWAY_SOURCE);

        List<SourceMatch> matches = findMatches(
                List.of(gateway),
                "policyEngine.acquireSnapshot(");

        assertEquals(1, matches.size(), () ->
                "DefaultSecurityGateway must have exactly one policy snapshot acquisition "
                        + "point per authorization flow, but found: " + matches);
    }

    @Test
    void onlyDefaultSecurityGatewayConstructsApprovedPlans() throws IOException {
        List<Path> productionSources = productionJavaSources();
        List<String> constructorPatterns = List.of(
                "new ApprovedQueryPlan(",
                "new ApprovedMetadataPlan(",
                "new ApprovedSamplePlan(",
                "new ApprovedAnalysisQueryPlan(");

        List<SourceMatch> matches = findMatches(productionSources, constructorPatterns);
        List<SourceMatch> violations = matches.stream()
                .filter(match -> !match.path().getFileName().toString().equals(GATEWAY_SOURCE))
                .toList();

        assertTrue(violations.isEmpty(), () ->
                "Approved plans must be constructed only by DefaultSecurityGateway. "
                        + "Unexpected construction sites: " + violations);
        assertEquals(6, matches.size(), () ->
                "Expected all current approved-plan construction paths to remain guarded by "
                        + "DefaultSecurityGateway. Found: " + matches);
    }

    @Test
    void onlyDefaultSecurityGatewayCallsDatabaseExecutors() throws IOException {
        List<Path> productionSources = productionJavaSources();
        List<String> invocationPatterns = List.of(
                "queryExecutor.execute(",
                "analysisQueryExecutor.execute(",
                "metadataExecutor.execute(",
                "metadataExecutor.prepareSample(");

        List<SourceMatch> matches = findMatches(productionSources, invocationPatterns);
        List<SourceMatch> violations = matches.stream()
                .filter(match -> !match.path().getFileName().toString().equals(GATEWAY_SOURCE))
                .toList();

        assertTrue(violations.isEmpty(), () ->
                "Database executors must be invoked only by DefaultSecurityGateway. "
                        + "Unexpected invocation sites: " + violations);
        assertEquals(4, matches.size(), () ->
                "Expected the current SQL, analysis, metadata, and sample execution paths to "
                        + "remain visible to this architecture check. Found: " + matches);
    }

    private Path findProductionSource(String fileName) throws IOException {
        List<Path> matches = productionJavaSources().stream()
                .filter(path -> path.getFileName().toString().equals(fileName))
                .toList();
        assertEquals(1, matches.size(), "Expected exactly one " + fileName);
        return matches.get(0);
    }

    private List<Path> productionJavaSources() throws IOException {
        assertTrue(Files.isDirectory(PRODUCTION_SOURCE_ROOT),
                "Production source root not found: " + PRODUCTION_SOURCE_ROOT);
        try (var paths = Files.walk(PRODUCTION_SOURCE_ROOT)) {
            return paths.filter(Files::isRegularFile)
                    .filter(path -> path.toString().endsWith(".java"))
                    .sorted()
                    .toList();
        }
    }

    private List<SourceMatch> findMatches(List<Path> sources, String pattern)
            throws IOException {
        return findMatches(sources, List.of(pattern));
    }

    private List<SourceMatch> findMatches(List<Path> sources, List<String> patterns)
            throws IOException {
        List<SourceMatch> matches = new ArrayList<>();
        for (Path source : sources) {
            List<String> lines = Files.readAllLines(source, StandardCharsets.UTF_8);
            for (int index = 0; index < lines.size(); index++) {
                String line = lines.get(index);
                for (String pattern : patterns) {
                    int offset = line.indexOf(pattern);
                    while (offset >= 0) {
                        matches.add(new SourceMatch(
                                PRODUCTION_SOURCE_ROOT.relativize(source),
                                index + 1,
                                pattern));
                        offset = line.indexOf(pattern, offset + pattern.length());
                    }
                }
            }
        }
        return matches;
    }

    private record SourceMatch(Path path, int line, String pattern) {
        @Override
        public String toString() {
            return path + ":" + line + " [" + pattern + "]";
        }
    }
}

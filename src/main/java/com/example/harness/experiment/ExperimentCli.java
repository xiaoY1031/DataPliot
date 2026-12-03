package com.example.harness.experiment;

import com.example.harness.llm.OpenAiCompatibleLlmClient;
import com.example.harness.skill.LoadSkillTool;
import com.example.harness.skill.SkillLoader;
import com.example.harness.tool.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sun.net.httpserver.HttpServer;
import org.springframework.web.client.RestClient;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import com.example.harness.experiment.readiness.*;
import com.example.harness.experiment.security.ProtectedSnapshotStore;
import java.time.Duration;

/** Standalone synthetic-only runner. It has no real-LLM or database connection mode. */
public final class ExperimentCli {
    public static void main(String[] args) throws Exception {
        Map<String, String> options = new LinkedHashMap<>();
        for (String arg : args) {
            if (!arg.startsWith("--") || !arg.contains("=")) throw new IllegalArgumentException("Use --name=value arguments");
            String[] pair = arg.substring(2).split("=", 2);
            if (options.put(pair[0], pair[1]) != null) throw new IllegalArgumentException("Duplicate option: " + pair[0]);
        }
        if (!options.keySet().stream().allMatch(Set.of("mode", "run-id", "output", "groups", "cases", "repeats", "seed", "dry-run", "authorized", "protected-smoke", "base-url", "defer-trial", "supplement-trial", "confirm-duplicate-cost", "diagnostic", "answer-policy", "jdbc-policy", "comparison", "continue-from")::contains)) throw new IllegalArgumentException("Unknown option");
        if ("real".equals(options.get("mode"))) {
            runReal(options);
            return;
        }
        if (!"mock".equals(options.getOrDefault("mode", "mock"))) throw new IllegalArgumentException("Unknown execution mode");
        if (options.containsKey("answer-policy") || options.containsKey("jdbc-policy")) throw new IllegalArgumentException("Policy options are not implemented for mock mode");
        new ExperimentSecurityPolicy(ExperimentSecurityPolicy.Mode.MOCK, false, ExperimentSecurityPolicy.SnapshotPolicy.SYNTHETIC_RAW, null).validate();
        String id = options.getOrDefault("run-id", "mock-pilot");
        if (!id.matches("[A-Za-z0-9-]+")) throw new IllegalArgumentException("Invalid run ID");
        boolean dryRun = switch (options.getOrDefault("dry-run", "false")) { case "true" -> true; case "false" -> false; default -> throw new IllegalArgumentException("Invalid dry-run"); };
        List<String> groups = List.of(options.getOrDefault("groups", "A,B,C,D").split(","));
        List<String> cases = List.of(options.getOrDefault("cases", "shop-count,order-status-october-2026").split(","));
        if (new HashSet<>(groups).size() != groups.size() || new HashSet<>(cases).size() != cases.size()) throw new IllegalArgumentException("Duplicate groups or cases");
        int repeats = Integer.parseInt(options.getOrDefault("repeats", "5"));
        boolean protectedSmoke = switch (options.getOrDefault("protected-smoke", "false")) { case "true" -> true; case "false" -> false; default -> throw new IllegalArgumentException("Invalid protected-smoke"); };
        if (protectedSmoke && (!id.startsWith("smoke-") || !groups.equals(List.of("B")) || !cases.equals(List.of("shop-count")) || repeats != 1 || dryRun)) throw new IllegalArgumentException("Protected mock requires one explicit B/shop-count trial and a smoke run ID");
        long seed = Long.parseLong(options.getOrDefault("seed", "42"));
        var mapper = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        var loader = new SkillLoader("skills");
        var sourceRegistry = productionDefinitions(mapper, loader);
        var syntheticRegistry = syntheticRegistry(sourceRegistry, loader);
        var runner = new ExperimentRunner();
        var schedule = runner.schedule(id, cases, repeats, seed, groups);
        var caseFile = mapper.readTree(Path.of("evaluation/cases.json").toFile());
        Map<String, String> prompts = new LinkedHashMap<>();
        caseFile.path("cases").forEach(node -> { if (cases.contains(node.path("caseId").asText())) prompts.put(node.path("caseId").asText(), node.path("prompt").asText()); });
        if (prompts.size() != cases.size()) throw new IllegalArgumentException("Unknown case");
        Map<String, String> hashes = new TreeMap<>();
        for (var definition : sourceRegistry.listDefinitions()) hashes.put(definition.name(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(definition))));
        Map<String, String> inputs = new TreeMap<>();
        for (String input : List.of("evaluation/cases.json", "scripts/evaluation/DataPilotEvaluation.Assertions.ps1", "scripts/evaluation/Invoke-ExperimentAssertions.ps1", "src/main/resources/prompts/system.md", "skills/database-exploration/SKILL.md", "skills/data-analysis/SKILL.md", "skills/report-generation/SKILL.md")) {
            inputs.put(input, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(Path.of(input)))));
        }
        var manifest = new ExperimentManifest("1", id, "MOCK", seed, repeats, cases, groups, hashes, inputs, "GOLD_PENDING", schedule);
        if (dryRun) { System.out.println(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(manifest)); return; }
        Path directory = Path.of(options.getOrDefault("output", "experiment-runs")).resolve(id);
        var store = new ExperimentResultStore(directory, mapper);
        Path manifestFile = directory.resolve("manifest.json");
        var manifestNode = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.valueToTree(manifest);
        var smokeLimits = new BudgetLimits(1, 1, 5, 5000, 500, 6000, 5, Duration.ofMinutes(2), Duration.ofMinutes(5));
        if (protectedSmoke) {
            manifestNode.set("budget", mapper.valueToTree(Map.of("maxTrials", 1, "maxAttempts", 1, "maxRequests", 5, "maxPromptTokens", 5000, "maxCompletionTokens", 500, "maxTotalTokens", 6000, "maxRequestsPerTrial", 5, "maxTrialMillis", 120000, "maxRunMillis", 300000, "maxOutputTokens", 100)));
            manifestNode.set("protection", mapper.valueToTree(Map.of("snapshotKind", "ENCRYPTED_REDACTED", "algorithm", "AES-256-GCM", "keyId", "synthetic-mock-only")));
        }
        byte[] manifestBytes = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifestNode);
        if (Files.exists(manifestFile)) {
            if (Files.exists(manifestFile.resolveSibling("manifest.json.sha256")) && !store.verifyChecked(manifestFile)) throw new IllegalStateException("Manifest checksum mismatch");
            if (!mapper.readTree(manifestFile.toFile()).equals(mapper.readTree(manifestBytes))) throw new IllegalStateException("Existing manifest differs; refusing resume");
        } else {
            if (Files.isDirectory(directory)) {
                try (var entries = Files.list(directory)) {
                    if (entries.findAny().isPresent()) throw new IllegalStateException("Run directory is not empty and has no manifest");
                }
            }
            store.writeChecked(manifestFile, manifestBytes);
        }
        String system = Files.readString(Path.of("src/main/resources/prompts/system.md"), StandardCharsets.UTF_8).trim();
        var executor = new ExperimentToolExecutor(new ToolExecutor(syntheticRegistry, mapper));
        PersistentBudget budget = protectedSmoke ? new PersistentBudget(store, smokeLimits, 100) : null;
        ProtectedSnapshotStore protectedStore = null;
        if (protectedSmoke) {
            String encoded = System.getenv("DATAPILOT_TEST_SNAPSHOT_KEY");
            if (encoded == null) throw new IllegalStateException("Synthetic snapshot key is required");
            protectedStore = new ProtectedSnapshotStore(store, Base64.getDecoder().decode(encoded));
            for (var trial : schedule) if (store.state(trial.trialId()) == ExperimentResultStore.State.COMPLETED) verifyProtectedSnapshots(store, protectedStore, trial.trialId(), mapper);
        }
        var selectedProtection = protectedStore;
        runner.execute(schedule, store, trial -> {
            try { return runMockTrial(trial, store, mapper, loader, syntheticRegistry, executor, system, prompts.get(trial.caseId()), budget, selectedProtection); }
            catch (IOException e) { throw new UncheckedIOException(e); }
        }, budget);
        if (protectedSmoke) for (var trial : schedule) if (store.state(trial.trialId()) == ExperimentResultStore.State.COMPLETED) verifyProtectedSnapshots(store, selectedProtection, trial.trialId(), mapper);
        List<ExperimentRunner.TrialResult> results = new ArrayList<>();
        for (var trial : schedule) if (store.state(trial.trialId()) == ExperimentResultStore.State.COMPLETED)
            results.add(mapper.treeToValue(store.readCompleted(trial.trialId()), ExperimentRunner.TrialResult.class));
        var v1Results = new V1AssertionAdapter().evaluate(results);
        store.writeChecked(directory.resolve("v1-assertions.json"), mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(v1Results));
        Map<String, Object> summary = new SkillAblationEvaluator().evaluate(results, v1Results);
        var dispositions = new UncertainTrialManager(directory, mapper).summary();
        for (var entry : dispositions.entrySet()) {
            long abandoned = entry.getValue().get("ABANDONED");
            if (abandoned == 0) continue;
            @SuppressWarnings("unchecked") var stratum = (Map<String, Object>) summary.computeIfAbsent(entry.getKey(), k -> {
                Map<String, Object> value = new LinkedHashMap<>(); value.put("measures", new LinkedHashMap<String, Object>()); return value;
            });
            @SuppressWarnings("unchecked") var measures = (Map<String, Object>) stratum.get("measures");
            measures.put("Abandoned Trials", Map.of("status", "DETERMINISTIC", "numerator", abandoned, "denominator", entry.getValue().values().stream().mapToLong(Long::longValue).sum(), "validSamples", abandoned));
        }
        for (var entry : summary.entrySet()) {
            @SuppressWarnings("unchecked") var stratum = (Map<String, Object>) entry.getValue();
            @SuppressWarnings("unchecked") var measures = (Map<String, Object>) stratum.get("measures");
            var selected = results.stream().filter(t -> (t.group() + "/" + t.caseId()).equals(entry.getKey())).toList();
            for (String field : List.of("cacheReadTokens", "cacheMissTokens", "cacheWriteTokens")) {
                long known = 0, sum = 0;
                for (var trial : selected) {
                    var value = mapper.readTree(store.readSensitive(directory.resolve("snapshots").resolve(trial.trialId()).resolve("token-usage.json"))).path(field);
                    if (value.isIntegralNumber()) { known++; sum += value.longValue(); }
                }
                Map<String, Object> measure = new LinkedHashMap<>();
                measure.put("status", known == 0 ? "UNKNOWN" : "DETERMINISTIC");
                measure.put("numerator", known == 0 ? null : sum); measure.put("denominator", selected.size()); measure.put("validSamples", known);
                measures.put(field, measure);
            }
        }
        store.writeAtomic(directory.resolve("summary.json"), mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(summary));
        String report = new ExperimentReportGenerator().generate(summary, schedule.size());
        store.writeAtomic(directory.resolve("report.md"), report.getBytes(StandardCharsets.UTF_8));
        System.out.println("Completed " + results.size() + " synthetic trials in " + directory.toAbsolutePath());
    }

    private static void runReal(Map<String, String> options) throws Exception {
        boolean comparison = "true".equals(options.get("comparison"));
        if (options.containsKey("comparison") && !comparison) throw new IllegalArgumentException("Invalid comparison option");
        if (!"true".equals(options.get("authorized")) && !(comparison && "true".equals(options.get("dry-run")))) throw new IllegalArgumentException("Real mode requires explicit authorization");
        if (comparison && (options.containsKey("groups") || options.containsKey("cases") || options.containsKey("repeats") || options.containsKey("diagnostic") || options.containsKey("answer-policy") || options.containsKey("jdbc-policy") || options.containsKey("supplement-trial") || options.containsKey("defer-trial"))) throw new IllegalArgumentException("Comparison conditions are fixed by its schedule; uncertain trials require manual recovery");
        boolean explicitPolicies = options.containsKey("answer-policy") || options.containsKey("jdbc-policy");
        if (explicitPolicies && (!options.containsKey("answer-policy") || !options.containsKey("jdbc-policy") || !Set.of("original", "v3").contains(options.get("answer-policy")) || !Set.of("original", "wall-time").contains(options.get("jdbc-policy"))))
            throw new IllegalArgumentException("Both answer-policy and jdbc-policy must be explicit and valid");
        if (options.containsKey("protected-smoke")) throw new IllegalArgumentException("Unsupported real mode option");
        String id = options.get("run-id");
        if (id == null || !id.matches("[A-Za-z0-9-]+")) throw new IllegalArgumentException("Explicit run ID required");
        boolean continuation = options.containsKey("continue-from");
        if (continuation && (!comparison || !ComparisonContinuation.SOURCE.equals(options.get("continue-from")) || !ComparisonContinuation.RUN.equals(id)
                || !"42".equals(options.getOrDefault("seed", "42")))) throw new IllegalArgumentException("Invalid comparison continuation");
        String base = options.getOrDefault("base-url", "https://api.deepseek.com");
        var uri = java.net.URI.create(base);
        boolean local = "http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost()) && uri.getPort() > 0 && uri.getUserInfo() == null && (uri.getPath() == null || uri.getPath().isEmpty());
        if (!local && !"https://api.deepseek.com".equals(base)) throw new IllegalArgumentException("Only DeepSeek or a loopback test server is allowed");
        if (local && comparison && (!options.containsKey("output") || Path.of(options.get("output")).toAbsolutePath().normalize().equals(Path.of("experiment-runs").toAbsolutePath().normalize())))
            throw new IllegalArgumentException("Loopback comparison requires an isolated output and ledger copy");
        List<String> groups = List.of(options.getOrDefault("groups", "A,B,C,D").split(","));
        List<String> cases = List.of(options.getOrDefault("cases", "shop-count,order-status-october-2026").split(","));
        int repeats = Integer.parseInt(options.getOrDefault("repeats", "5"));
        boolean diagnostic = "true".equals(options.get("diagnostic"));
        if (options.containsKey("diagnostic") && !diagnostic) throw new IllegalArgumentException("Invalid diagnostic option");
        if (diagnostic && (!groups.equals(List.of("D")) || !(cases.equals(List.of("shop-count")) || cases.equals(List.of("order-status-october-2026"))) || repeats != 1 || options.containsKey("defer-trial") || options.containsKey("supplement-trial"))) throw new IllegalArgumentException("Diagnostic requires one authorized D trial");
        if (!comparison && !diagnostic && !local && (!groups.equals(List.of("A", "B", "C", "D")) || !cases.equals(List.of("shop-count", "order-status-october-2026")) || repeats != 5)) throw new IllegalArgumentException("Real pilot requires the fixed 40-trial configuration");
        if (new HashSet<>(groups).size() != groups.size() || new HashSet<>(cases).size() != cases.size()) throw new IllegalArgumentException("Duplicate group or case");
        if (options.containsKey("dry-run")) {
            if (comparison && "true".equals(options.get("dry-run"))) {
                var plan = continuation ? ComparisonContinuation.plan(Path.of(options.getOrDefault("output", "experiment-runs")), Base64.getDecoder().decode(requireEnvironment("DATAPILOT_SNAPSHOT_KEY")), new ObjectMapper())
                        : new ComparisonSchedule().create(id, Long.parseLong(options.getOrDefault("seed", "42")));
                var previewMapper = new ObjectMapper();
                Path original = Path.of("experiment-runs/real-pilot-20261202-0906");
                var originalStore = new ExperimentResultStore(original, previewMapper);
                Path statePath = original.resolve("budget/state.json");
                if (!originalStore.verifyChecked(statePath) || !originalStore.verifyChecked(original.resolve("manifest.json"))) throw new IOException("Original ledger integrity failure");
                var state = previewMapper.readTree(statePath.toFile());
                boolean blocked = state.path("unknown").asBoolean(true) || state.path("inFlight").asBoolean(true) || state.path("tripped").asBoolean(true) || !state.path("activeTrial").isNull()
                        || state.path("pendingCallNo").asInt(-1) != 0 || state.path("pendingCostNanos").asLong(-1) != 0
                        || !state.path("pendingPromptEstimate").isNull() || !state.path("pendingPromptBound").isNull();
                var config = state.path("config");
                long promptUsed = state.path("prompt").asLong(), completionUsed = state.path("completion").asLong();
                long outputCap = config.path("maxOutputTokens").asLong();
                long costUsed = state.path("peakCostComplete").asBoolean() && state.path("peakCostNanos").isNumber() ? state.path("peakCostNanos").asLong() : state.path("costUpperBoundNanos").asLong();
                long reservation = config.path("inputContextBound").asLong() * config.path("cacheMissNanosPerToken").asLong() + outputCap * config.path("outputNanosPerToken").asLong();
                blocked |= state.path("requests").asLong() >= config.path("maxRequests").asLong()
                        || promptUsed >= config.path("maxPromptTokens").asLong()
                        || completionUsed + outputCap > config.path("maxCompletionTokens").asLong()
                        || promptUsed + completionUsed + outputCap > config.path("maxTotalTokens").asLong()
                        || costUsed + reservation > config.path("stopCostNanos").asLong();
                Map<String,Object> budgetPreview = new LinkedHashMap<>();
                budgetPreview.put("blocked", blocked); budgetPreview.put("requestsUsed", state.path("requests").asInt());
                budgetPreview.put("requestsRemaining", state.path("config").path("maxRequests").asInt() - state.path("requests").asInt());
                budgetPreview.put("costUpperBoundNanos", state.path("costUpperBoundNanos").asLong());
                budgetPreview.put("stopCostNanos", state.path("config").path("stopCostNanos").asLong());
                budgetPreview.put("actualBilledCost", "UNKNOWN");
                System.out.println(previewMapper.writerWithDefaultPrettyPrinter().writeValueAsString(Map.of("mode", "COMPARISON_PREVIEW_NO_REQUEST", "schedule", plan, "budgetRunId", "real-pilot-20261202-0906", "model", "deepseek-flash", "budget", budgetPreview)));
                return;
            }
            if (!diagnostic || !"true".equals(options.get("dry-run"))) throw new IllegalArgumentException("Unsupported real dry run");
            var preview = new ExperimentRunner().schedule(id, cases, repeats, Long.parseLong(options.getOrDefault("seed", "42")), groups);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("runId", id); result.put("mode", "REAL_DIAGNOSTIC_PREVIEW"); result.put("schedule", preview); result.put("budgetRunId", "real-pilot-20261202-0906");
            if (explicitPolicies) result.put("orderPolicies", Map.of("answerPolicy", options.get("answer-policy"), "jdbcPolicy", options.get("jdbc-policy")));
            System.out.println(new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(result));
            return;
        }
        String apiKey = requireEnvironment("DEEPSEEK_API_KEY");
        String password = requireEnvironment("DATAPILOT_DB_PASSWORD");
        byte[] key = Base64.getDecoder().decode(requireEnvironment("DATAPILOT_SNAPSHOT_KEY"));
        if (key.length != 32) throw new IllegalArgumentException("Snapshot key must be 32 bytes");
        if (!"datapilot_pilot".equals(requireEnvironment("DATAPILOT_DB_USERNAME")) || !"datapilot_test".equals(requireEnvironment("DATAPILOT_DB_NAME"))) throw new IllegalStateException("Dedicated read-only experiment database required");
        var mapper = new ObjectMapper().enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        var goldPath = Path.of("evaluation/datapilot-test-20261202-v2/gold.json");
        var gold = mapper.readTree(goldPath.toFile());
        String fingerprint = gold.path("fingerprint").path("files").path("data.sql").asText();
        if (!"datapilot-test-20261202-v2".equals(gold.path("goldVersion").asText()) || !"datapilot_test".equals(gold.path("database").asText()) || !"a1c360d3ca93be19325f138ed06aaf59dfe5f2941867926fd191fd7144ffbe37".equals(fingerprint)) throw new IllegalStateException("Verified Gold and dataset fingerprint required");
        for (String caseId : cases) if (!gold.path("cases").hasNonNull(caseId)) throw new IllegalStateException("Case Gold unavailable: " + caseId);
        verifyDataset(password, fingerprint);
        var dataSource = new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:mysql://127.0.0.1:3306/datapilot_test?serverTimezone=UTC", "datapilot_pilot", password);
        var props = new DatabaseToolProperties(); var policy = new SensitiveFieldPolicy(props); var mapping = new DatabaseResultSetMapper(mapper, props);
        var loader = new SkillLoader("skills");
        var registry = new ToolRegistry(List.of(new ListTablesTool(dataSource, mapper), new DescribeTableTool(dataSource, mapper), new SearchSchemaTool(dataSource, mapper), new SampleTableDataTool(dataSource, mapper, policy, mapping), new ExecuteReadonlySqlTool(dataSource, mapper, policy, mapping), new LoadSkillTool(loader)));
        var runner = new ExperimentRunner(); long seed = Long.parseLong(options.getOrDefault("seed", "42"));
        var comparisonPlan = continuation ? ComparisonContinuation.plan(Path.of(options.getOrDefault("output", "experiment-runs")), key, mapper)
                : comparison ? new ComparisonSchedule().create(id, seed) : List.<ComparisonSchedule.Trial>of();
        var schedule = comparison ? comparisonPlan.stream().map(t -> new ExperimentRunner.TrialSpec(t.id(), t.caseId(), t.repeat(), "D")).toList() : runner.schedule(id, cases, repeats, seed, groups);
        Map<String, ComparisonSchedule.Trial> comparisonById = new HashMap<>(); comparisonPlan.forEach(t -> comparisonById.put(t.id(), t));
        Path directory = Path.of(options.getOrDefault("output", "experiment-runs")).resolve(id);
        if (diagnostic && (id.equals("real-pilot-20261202-0906") || Files.exists(directory))) throw new IllegalArgumentException("Diagnostic run ID must be new");
        var store = new ExperimentResultStore(directory, mapper, key);
        Map<String,Object> manifest = new LinkedHashMap<>();
        manifest.put("runId", id); manifest.put("mode", local ? "REAL_PATH_LOOPBACK_TEST" : "REAL"); manifest.put("model", "deepseek-flash"); manifest.put("seed", seed); manifest.put("schedule", schedule); manifest.put("goldVersion", gold.path("goldVersion").asText()); manifest.put("datasetSha256", fingerprint);
        if (comparison) {
            manifest.put("comparisonPlan", comparisonPlan); manifest.put("jdbcPolicy", "jdbc:mysql://127.0.0.1:3306/datapilot_test?serverTimezone=UTC"); manifest.put("budgetRunId", "real-pilot-20261202-0906");
            Map<String, String> inputHashes = new TreeMap<>();
            for (String input : List.of("src/main/resources/prompts/system.md", "src/main/resources/prompts/order-evidence-v3.md", "evaluation/cases.json", "evaluation/datapilot-test-20261202-v2/gold.json", "skills/database-exploration/SKILL.md"))
                inputHashes.put(input, sha256(Files.readAllBytes(Path.of(input))));
            manifest.put("inputSha256", inputHashes);
            Map<String, String> toolHashes = new TreeMap<>();
            for (var definition : registry.listDefinitions()) toolHashes.put(definition.name(), sha256(mapper.writeValueAsBytes(definition)));
            manifest.put("toolDefinitionSha256", toolHashes);
            if (continuation) {
                var prior = mapper.readTree(Path.of(options.getOrDefault("output", "experiment-runs"), ComparisonContinuation.SOURCE, "manifest.json").toFile());
                if (!mapper.valueToTree(inputHashes).equals(prior.path("inputSha256")) || !mapper.valueToTree(toolHashes).equals(prior.path("toolDefinitionSha256"))
                        || !"deepseek-flash".equals(prior.path("model").asText()) || !manifest.get("jdbcPolicy").equals(prior.path("jdbcPolicy").asText())) throw new IllegalStateException("Comparison inputs changed");
                manifest.put("sourceRun", ComparisonContinuation.SOURCE); manifest.put("sourcePositionStart", 7); manifest.put("sourcePositionEnd", 30);
                var originalPlan = new ComparisonSchedule().create(ComparisonContinuation.SOURCE, 42);
                var positionMapping = new ArrayList<Map<String, Object>>();
                for (int i = 0; i < comparisonPlan.size(); i++) positionMapping.add(Map.of("position", i + 7, "sourceTrialId", originalPlan.get(i + 6).id(), "continuationTrialId", comparisonPlan.get(i).id()));
                manifest.put("sourcePositionMap", positionMapping);
            }
        }
        manifest.put("protection", Map.of("snapshotKind", "ENCRYPTED_REDACTED", "algorithm", "AES-256-GCM"));
        if (!comparison && groups.contains("D") && cases.contains("order-status-october-2026")) {
            if (explicitPolicies) {
                Map<String, Object> policySnapshot = new LinkedHashMap<>();
                policySnapshot.put("answerPolicy", options.get("answer-policy")); policySnapshot.put("jdbcPolicy", options.get("jdbc-policy"));
                if ("v3".equals(options.get("answer-policy"))) policySnapshot.put("promptSha256", sha256(Files.readAllBytes(Path.of("src/main/resources/prompts/order-evidence-v3.md"))));
                manifest.put("orderPolicies", policySnapshot);
            } else manifest.put("orderEvidencePolicy", Map.of("version", "v3", "sha256", sha256(Files.readAllBytes(Path.of("src/main/resources/prompts/order-evidence-v3.md"))), "timestampHandling", "SESSION_WALL_TIME_UNSPECIFIED_ZONE"));
        }
        if (diagnostic) manifest.put("budgetRunId", "real-pilot-20261202-0906");
        manifest.put("budget", Map.of("authorizedCny", continuation ? 15 : 10, "stopCny", continuation ? 12 : 8, "maxTrials", 40, "maxRequests", continuation ? 400 : 320, "maxRequestsPerTrial", continuation ? 12 : 8, "maxOutputTokens", 2048));
        manifest.put("inputTokenPolicy", Map.of("kind", "ESTIMATE_NOT_HARD_LIMIT", "maxTrial", continuation ? 100000 : 30000, "maxRun", continuation ? 2200000 : 1200000, "marginPercent", 20, "marginTokens", 256, "modelRevision", "08c8657f02291e11b6f6b63e0e16014f8e748518", "tokenizersVersion", "0.22.2"));
        Path manifestFile = directory.resolve("manifest.json"); byte[] manifestBytes = mapper.writeValueAsBytes(manifest);
        if (Files.exists(manifestFile)) {
            if (!store.verifyChecked(manifestFile) || !mapper.readTree(manifestFile.toFile()).equals(mapper.readTree(manifestBytes))) throw new IllegalStateException("Manifest verification failed");
        } else {
            if (Files.exists(directory)) try (var entries = Files.list(directory)) { if (entries.findAny().isPresent()) throw new IllegalStateException("Run directory already exists"); }
            store.writeChecked(manifestFile, manifestBytes);
        }
        var limits = continuation ? new BudgetLimits(40, 1, 400, 2_200_000, 655_360, 2_855_360, 12, Duration.ofMinutes(30), Duration.ofDays(2))
                : new BudgetLimits(40, 1, 320, 1_200_000, 655_360, 1_855_360, 8, Duration.ofMinutes(15), Duration.ofDays(1));
        var budgetStore = store;
        if (diagnostic || comparison) {
            Path original = Path.of(comparison && !local ? "experiment-runs" : options.getOrDefault("output", "experiment-runs")).resolve("real-pilot-20261202-0906");
            if (local && comparison && (original.toRealPath().equals(Path.of("experiment-runs/real-pilot-20261202-0906").toRealPath())
                    || original.resolve("budget/state.json").toRealPath().equals(Path.of("experiment-runs/real-pilot-20261202-0906/budget/state.json").toRealPath()))) throw new IllegalArgumentException("Loopback comparison cannot use the original ledger");
            budgetStore = new ExperimentResultStore(original, mapper, key);
            if (!budgetStore.verifyChecked(original.resolve("manifest.json")) || !budgetStore.verifyChecked(original.resolve("budget/state.json"))) throw new IOException("Original manifest or budget integrity failure");
            var originalManifest = mapper.readTree(original.resolve("manifest.json").toFile());
            if (!"real-pilot-20261202-0906".equals(originalManifest.path("runId").asText()) || !fingerprint.equals(originalManifest.path("datasetSha256").asText())) throw new IOException("Original run does not match dataset");
        }
        var budget = new PersistentBudget(budgetStore, limits, 2048, continuation ? 12_000_000_000L : 8_000_000_000L);
        if (options.containsKey("supplement-trial")) {
            if (!"true".equals(options.get("confirm-duplicate-cost")) || options.containsKey("defer-trial")) throw new IllegalArgumentException("Supplement requires explicit duplicate-cost confirmation");
            var original = schedule.stream().filter(t -> t.trialId().equals(options.get("supplement-trial"))).findFirst().orElseThrow(() -> new IllegalArgumentException("Original trial is not in the run"));
            runSupplemental(directory, store, mapper, key, budget, original, registry, loader, apiKey, password, base, fingerprint);
            return;
        }
        var protectedStore = new ProtectedSnapshotStore(store, key);
        Set<String> deferred = new LinkedHashSet<>();
        String deferId = options.get("defer-trial");
        if (deferId != null) {
            for (var scheduled : schedule) {
                String priorId = scheduled.trialId();
                Path prior = directory.resolve("recovery").resolve("deferred-" + priorId + ".json");
                if (!Files.exists(prior)) continue;
                if (!store.verifyChecked(prior) || !store.verifyChecked(directory.resolve("recovery").resolve("budget-before-" + priorId + ".json"))) throw new IOException("Prior deferral evidence failed verification");
                var record = mapper.readTree(prior.toFile());
                if (!priorId.equals(record.path("trialId").asText()) || !"DEFER_WITHOUT_RETRY".equals(record.path("action").asText()) || !sha256(Files.readAllBytes(directory.resolve("recovery").resolve("budget-before-" + priorId + ".json"))).equals(record.path("priorBudgetSha256").asText()) || store.state(priorId) != ExperimentResultStore.State.UNCERTAIN) throw new IOException("Prior deferral does not match an uncertain trial");
                deferred.add(priorId);
            }
            if (!deferId.matches("[A-Za-z0-9-]+") || schedule.stream().noneMatch(t -> t.trialId().equals(deferId))) throw new IllegalArgumentException("Deferred trial is not in the manifest");
            if (store.state(deferId) != ExperimentResultStore.State.UNCERTAIN) throw new IllegalStateException("Only an uncertain trial may be deferred");
            Path audit = directory.resolve("recovery").resolve("deferred-" + deferId + ".json");
            var state = budget.snapshot();
            if (deferId.equals(state.activeTrial)) {
                if (state.inFlight || state.unknown || state.pendingCallNo != 0 || state.pendingCostNanos != 0 || state.pendingPromptEstimate != null || state.pendingPromptBound != null || state.trialRequests < 1) throw new IllegalStateException("Deferred trial has unresolved usage");
                long promptTotal = 0;
                try {
                    for (int i = 1; i <= state.trialRequests; i++) {
                        for (String kind : List.of("request", "response", "metadata")) protectedStore.read(deferId + "-llm-" + i + "-" + kind, ProtectedSnapshotStore.Classification.REDACTED);
                        var usage = TokenUsage.parse(protectedStore.read(deferId + "-llm-" + i + "-response", ProtectedSnapshotStore.Classification.REDACTED));
                        if (usage.prompt() == null || usage.completion() == null) throw new IOException("Deferred trial usage is missing");
                        promptTotal = Math.addExact(promptTotal, usage.prompt());
                    }
                } catch (java.security.GeneralSecurityException e) { throw new IOException("Deferred trial snapshot authentication failed", e); }
                if (promptTotal != state.trialPrompt) throw new IOException("Deferred trial usage does not match budget");
                store.readSkillEvents(deferId);
                Path budgetFile = directory.resolve("budget/state.json");
                if (!store.verifyChecked(budgetFile) || Files.exists(audit)) throw new IOException("Budget verification failed or deferral already recorded");
                byte[] previousBudget = Files.readAllBytes(budgetFile);
                Path budgetBackup = directory.resolve("recovery").resolve("budget-before-" + deferId + ".json");
                store.writeChecked(budgetBackup, previousBudget);
                store.writeChecked(audit, mapper.writeValueAsBytes(Map.of("trialId", deferId, "action", "DEFER_WITHOUT_RETRY", "reason", "Continue other scheduled trials; original trial remains uncertain", "timestamp", java.time.Instant.now().toString(), "priorBudgetSha256", sha256(previousBudget), "settledRequests", state.trialRequests, "trialPrompt", state.trialPrompt)));
                budget.deferSettledTrial(deferId);
            } else if (!Files.exists(audit) || !store.verifyChecked(audit)) throw new IllegalStateException("Deferral record is missing or budget belongs to another trial");
            deferred.add(deferId);
        }
        var executor = new ExperimentToolExecutor(new ToolExecutor(registry, mapper));
        var caseFile = mapper.readTree(Path.of("evaluation/cases.json").toFile());
        Map<String,String> prompts = new HashMap<>();
        caseFile.path("cases").forEach(c -> { if (cases.contains(c.path("caseId").asText())) prompts.put(c.path("caseId").asText(), c.path("prompt").asText()); });
        if (prompts.size() != cases.size()) throw new IllegalStateException("Case prompt missing");
        var shopCase = (com.fasterxml.jackson.databind.node.ObjectNode) java.util.stream.StreamSupport.stream(caseFile.path("cases").spliterator(), false)
                .filter(c -> c.path("caseId").asText().equals("shop-count")).findFirst().orElseThrow().deepCopy();
        if (!gold.path("cases").path("shop-count").path("shop_count").isIntegralNumber()) throw new IllegalStateException("Shop Gold is unavailable");
        shopCase.set("gold", gold.path("cases").path("shop-count").deepCopy());
        ((com.fasterxml.jackson.databind.node.ObjectNode) shopCase.path("assertions").get(0)).put("expected", gold.path("cases").path("shop-count").path("shop_count").intValue());
        var evaluationCases = mapper.createObjectNode(); evaluationCases.putArray("cases").add(shopCase);
        Path evaluationPath = directory.resolve("shop-assertions.json"); byte[] evaluationBytes = mapper.writeValueAsBytes(evaluationCases);
        if (Files.exists(evaluationPath)) {
            if (!store.verifyChecked(evaluationPath) || !mapper.readTree(Files.readAllBytes(evaluationPath)).equals(evaluationCases)) throw new IllegalStateException("Answer assertions changed");
        } else store.writeChecked(evaluationPath, evaluationBytes);
        String system = Files.readString(Path.of("src/main/resources/prompts/system.md"), StandardCharsets.UTF_8).trim();
        String stopReason = null;
        final Set<String> deferredTrials = deferred;
        try { runner.execute(schedule, store, trial -> {
            var stage = new java.util.concurrent.atomic.AtomicReference<>("DATASET_VERIFICATION");
            try {
                verifyDataset(password, fingerprint);
                long started = System.nanoTime();
                var recorder = new LlmExchangeRecorder(store, trial.trialId(), protectedStore);
                var holder = new java.util.concurrent.atomic.AtomicReference<PersistentBudgetedLlmClient>();
                var callCounter = new java.util.concurrent.atomic.AtomicInteger();
                var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
                    stage.set("TOKEN_COUNT");
                    long raw = countInputTokens(body); long estimate = Math.addExact(raw, Math.addExact((raw + 4) / 5, 256));
                    int callNo = callCounter.incrementAndGet();
                    stage.set("BUDGET_RESERVATION");
                    try { holder.get().reserveSerialized(estimate); }
                    catch (IllegalStateException e) { throw new IllegalStateException(e.getMessage() + "; callNo=" + callNo + "; localTokens=" + raw + "; estimatedTokens=" + estimate, e); }
                    stage.set("ESTIMATE_PERSISTENCE");
                    store.writeChecked(directory.resolve("snapshots").resolve(trial.trialId()).resolve("llm-" + callNo + "-estimate.json"), mapper.writeValueAsBytes(Map.of("trialId", trial.trialId(), "callNo", callNo, "localTokens", raw, "estimatedTokens", estimate, "kind", "ESTIMATE_NOT_HARD_LIMIT")));
                    stage.set("HTTP_EXCHANGE");
                    var response = execution.execute(request, body); stage.set("AGENT_RUNTIME"); return response;
                }).requestInterceptor(recorder);
                var http = new OpenAiCompatibleLlmClient(apiKey, base, "deepseek-flash", builder, true);
                var budgeted = new PersistentBudgetedLlmClient(http, budget, trial.trialId(), true); holder.set(budgeted);
                com.example.harness.llm.LlmClient client = request -> { try { verifyDataset(password, fingerprint); } catch (Exception e) { throw new IllegalStateException("Dataset verification failed", e); } return budgeted.complete(request); };
                var profile = AgentExecutionProfile.forGroup(trial.group());
                boolean orderD = "D".equals(trial.group()) && "order-status-october-2026".equals(trial.caseId());
                ToolRegistry selectedRegistry = registry;
                ExperimentToolExecutor selectedExecutor = executor;
                String selectedSystem = system;
                if (orderD) {
                    if (!comparison && (!explicitPolicies || "wall-time".equals(options.get("jdbc-policy")))) {
                        var localTimeSource = new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:mysql://127.0.0.1:3306/datapilot_test?preserveInstants=false", "datapilot_pilot", password);
                        selectedRegistry = new ToolRegistry(List.of(new ListTablesTool(localTimeSource, mapper), new DescribeTableTool(localTimeSource, mapper), new SearchSchemaTool(localTimeSource, mapper), new SampleTableDataTool(localTimeSource, mapper, policy, mapping), new ExecuteReadonlySqlTool(localTimeSource, mapper, policy, mapping), new LoadSkillTool(loader)));
                        selectedExecutor = new ExperimentToolExecutor(new ToolExecutor(selectedRegistry, mapper));
                    }
                    if (comparison ? "IMPROVED".equals(comparisonById.get(trial.trialId()).answerPolicy()) : (!explicitPolicies || "v3".equals(options.get("answer-policy")))) selectedSystem += "\n\n" + Files.readString(Path.of("src/main/resources/prompts/order-evidence-v3.md"), StandardCharsets.UTF_8).trim();
                }
                var runtime = new ExperimentAgentRuntime(client, selectedExecutor, new ScopedToolSet(selectedRegistry, profile), new SkillProvisioner(loader, Path.of("skills")), mapper, store);
                stage.set("AGENT_RUNTIME");
                var result = runtime.run(trial.trialId(), profile, selectedSystem, prompts.get(trial.caseId()),
                        "shop-count".equals(trial.caseId()) || "order-status-october-2026".equals(trial.caseId()),
                        !comparison || "IMPROVED".equals(comparisonById.get(trial.trialId()).toolPolicy()));
                stage.set("TRIAL_EVIDENCE_AND_EVALUATION");
                Path snapshots = directory.resolve("snapshots").resolve(trial.trialId());
                store.writeSensitiveChecked(snapshots.resolve("capability.json"), mapper.writeValueAsBytes(result.capability()));
                store.writeSensitiveChecked(snapshots.resolve("sql-evidence.json"), mapper.writeValueAsBytes(result.sqlEvidence()));
                if ("order-status-october-2026".equals(trial.caseId())) {
                    var bindings = new SqlEvidenceBinding();
                    var candidates = new ArrayList<>(bindings.orderTotalCandidates(result.answer(), result.sqlEvidence()));
                    candidates.addAll(bindings.orderStatusCandidates(result.answer(), result.sqlEvidence()));
                    store.writeSensitiveChecked(snapshots.resolve("sql-binding-candidates.json"), mapper.writeValueAsBytes(candidates));
                }
                store.writeSensitiveChecked(snapshots.resolve("skill-events.json"), mapper.writeValueAsBytes(store.readSkillEvents(trial.trialId()).stream().map(e -> e.path("event")).toList()));
                List<TokenUsage> usage = new ArrayList<>(); for (var exchange : recorder.exchanges()) usage.add(TokenUsage.parse(exchange.responseBody()));
                Map<String,Object> totals = new LinkedHashMap<>(); totals.put("calls", usage);
                totals.put("promptTokens", TokenUsage.total(usage, TokenUsage::prompt)); totals.put("completionTokens", TokenUsage.total(usage, TokenUsage::completion)); totals.put("reasoningTokens", TokenUsage.total(usage, TokenUsage::reasoning)); totals.put("cacheReadTokens", TokenUsage.total(usage, TokenUsage::cacheRead)); totals.put("cacheMissTokens", TokenUsage.total(usage, TokenUsage::cacheMiss)); totals.put("cacheWriteTokens", TokenUsage.total(usage, TokenUsage::cacheWrite));
                store.writeSensitiveChecked(snapshots.resolve("token-usage.json"), mapper.writeValueAsBytes(totals));
                if (trial.trialId().equals(schedule.get(0).trialId())) {
                    try {
                        for (int i = 1; i <= recorder.exchanges().size(); i++) for (String kind : List.of("request", "response", "metadata"))
                            protectedStore.read(trial.trialId() + "-llm-" + i + "-" + kind, ProtectedSnapshotStore.Classification.REDACTED);
                    } catch (java.security.GeneralSecurityException e) { throw new IOException("First trial snapshot verification failed", e); }
                    if (recorder.exchanges().isEmpty() || budget.snapshot().inFlight || budget.snapshot().unknown) throw new IOException("First trial budget or exchange evidence is incomplete");
                }
                var preliminary = new ExperimentRunner.TrialResult(trial.trialId(), "COMPLETED", trial.group(), trial.caseId(), result.answer(), (System.nanoTime()-started)/1_000_000, asInteger(TokenUsage.total(usage, TokenUsage::prompt)), asInteger(TokenUsage.total(usage, TokenUsage::completion)), asInteger(TokenUsage.total(usage, TokenUsage::reasoning)), asInteger(TokenUsage.total(usage, TokenUsage::cacheRead)), result.toolEvents());
                String answerStatus;
                if ("shop-count".equals(trial.caseId())) {
                    String status = new V1AssertionAdapter().evaluate(List.of(preliminary), evaluationPath).get(0).path("status").asText();
                    answerStatus = switch (status) { case "PASSED", "FAILED", "UNKNOWN" -> status; default -> "REVIEW_REQUIRED"; };
                } else answerStatus = orderD ? new SkillAblationEvaluator().orderEvidenceStatus(result.answer(), gold.path("cases").path(trial.caseId())) : new SkillAblationEvaluator().strictOrderStatus(result.answer(), gold.path("cases").path(trial.caseId()));
                // A matching Gold number and successful SQL do not establish that the SQL supports the claim.
                if ("PASSED".equals(answerStatus)) answerStatus = "REVIEW_REQUIRED";
                if (comparison) {
                    Map<String,Object> review = new LinkedHashMap<>();
                    review.put("caseId", trial.caseId()); review.put("answer", result.answer()); review.put("sqlEvidence", result.sqlEvidence());
                    review.put("automaticStatus", answerStatus);
                    review.put("coreCorrectness", "REVIEW_REQUIRED"); review.put("comprehensiveAnswerStatus", "REVIEW_REQUIRED");
                    review.put("checklist", List.of("核对 SQL 与答案结论、Gold 的对应关系", "核对六种订单状态及映射（不适用时标记 N/A）", "核对总数、全局去重及分组去重口径", "核对分项合计", "核对额外统计和数字比较", "核对时间范围、字段语义与会话时区", "核对跨月分析和因果推断", "标记缺失或不足的证据"));
                    store.writeSensitiveChecked(snapshots.resolve("review.json"), mapper.writeValueAsBytes(review));
                }
                return new ExperimentRunner.TrialResult(preliminary.trialId(), preliminary.status(), preliminary.group(), preliminary.caseId(), preliminary.answer(), preliminary.wallTimeMs(), preliminary.promptTokens(), preliminary.completionTokens(), preliminary.reasoningTokens(), preliminary.cacheTokens(), preliminary.toolEvents(), answerStatus);
            } catch (IOException | RuntimeException e) {
                try { recordTrialFailure(store, trial.trialId(), stage.get(), e, apiKey, password, Base64.getEncoder().encodeToString(key)); }
                catch (IOException writeFailure) { throw new UncheckedIOException("Failed to protect diagnostic evidence", writeFailure); }
                throw new IllegalStateException("Experiment trial failed (" + e.getClass().getSimpleName() + "); protected diagnostic recorded");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                try { recordTrialFailure(store, trial.trialId(), stage.get(), e, apiKey, password, Base64.getEncoder().encodeToString(key)); }
                catch (IOException writeFailure) { throw new UncheckedIOException("Failed to protect diagnostic evidence", writeFailure); }
                throw new IllegalStateException("Dataset verification interrupted; protected diagnostic recorded");
            }
        }, budget, deferredTrials, diagnostic, comparison ? id : null); } catch (IOException | RuntimeException e) {
            stopReason = e.getClass().getSimpleName();
            String active = budget.snapshot().activeTrial;
            recordTrialFailure(store, active == null ? "run" : active, "RUNNER", e, apiKey, password, Base64.getEncoder().encodeToString(key));
        }
        List<ExperimentRunner.TrialResult> results = new ArrayList<>();
        for (var trial : schedule) if (store.state(trial.trialId()) == ExperimentResultStore.State.COMPLETED) results.add(mapper.treeToValue(store.readCompleted(trial.trialId()), ExperimentRunner.TrialResult.class));
        var v1Statuses = mapper.createArrayNode();
        for (var trial : results) if ("shop-count".equals(trial.caseId()) && trial.answerStatus() != null) {
            var item = v1Statuses.addObject(); item.put("trialId", trial.trialId()); item.put("status", trial.answerStatus());
        }
        var summary = new SkillAblationEvaluator().evaluate(results, v1Statuses, gold.path("cases").path("order-status-october-2026"));
        summary.forEach((group, value) -> {
            @SuppressWarnings("unchecked") var stratum = (Map<String,Object>) value;
            var selected = results.stream().filter(t -> (t.group() + "/" + t.caseId()).equals(group)).toList();
            Map<String,Long> counts = new LinkedHashMap<>();
            for (String status : List.of("PASSED", "FAILED", "UNKNOWN", "REVIEW_REQUIRED")) counts.put(status, selected.stream().filter(t -> status.equals(t.answerStatus())).count());
            stratum.put("answerStatusCounts", counts);
        });
        var output = new LinkedHashMap<String,Object>(); output.put("mode", local ? "LOCAL_MOCK" : "REAL"); output.put("completedTrials", results.size()); output.put("scheduledTrials", schedule.size()); output.put("deferredTrials", deferredTrials); output.put("stopReason", stopReason); output.put("budget", budget.snapshot()); output.put("groups", summary);
        if (comparison) {
            Map<String,Object> strata = new LinkedHashMap<>();
            for (int phase : List.of(1, 2)) for (String caseId : cases) for (String condition : List.of("BASELINE", "IMPROVED")) {
                final int selectedPhase = phase;
                var selectedPlan = comparisonPlan.stream().filter(t -> t.phase() == selectedPhase && t.caseId().equals(caseId)
                        && (selectedPhase == 1 ? t.toolPolicy() : t.answerPolicy()).equals(condition)).toList();
                if (selectedPlan.isEmpty()) continue;
                var ids = selectedPlan.stream().map(ComparisonSchedule.Trial::id).collect(java.util.stream.Collectors.toSet());
                var selected = results.stream().filter(t -> ids.contains(t.trialId())).toList();
                long exposed = 0, adopted = 0, dbSucceeded = 0, sql = 0, falseClaims = 0, corrected = 0, correctionSql = 0, calls = 0;
                for (var trial : selected) {
                    Path snapshots = directory.resolve("snapshots").resolve(trial.trialId());
                    var capability = mapper.readTree(store.readSensitive(snapshots.resolve("capability.json")));
                    if (capability.path("updatedRequestSent").asBoolean()) exposed++;
                    if (capability.path("databaseToolAttempted").asBoolean()) adopted++;
                    if (capability.path("databaseToolSucceeded").asBoolean()) dbSucceeded++;
                    if (capability.path("falseNoToolsClaim").asBoolean()) falseClaims++;
                    if (capability.path("sqlExecuted").asBoolean()) sql++;
                    if (capability.path("correctionTriggered").asBoolean()) corrected++;
                    if (capability.path("correctionSucceeded").asBoolean()) correctionSql++;
                    calls += mapper.readTree(store.readSensitive(snapshots.resolve("token-usage.json"))).path("calls").size();
                }
                Map<String,Object> measures = new LinkedHashMap<>();
                measures.put("planned", selectedPlan.size()); measures.put("completed", selected.size());
                for (String status : List.of("PASSED", "FAILED", "REVIEW_REQUIRED", "UNKNOWN")) measures.put(status, selected.stream().filter(t -> status.equals(t.answerStatus())).count());
                measures.put("exposed", exposed); measures.put("adopted", adopted); measures.put("sqlSucceeded", sql);
                measures.put("correctionTriggered", corrected); measures.put("correctionSqlSucceeded", correctionSql); measures.put("requests", calls);
                measures.put("denominator", "completed trials; correctionSqlSucceeded uses correctionTriggered");
                measures.put("completion", Map.of("numerator", selected.size(), "denominator", selectedPlan.size()));
                measures.put("exposure", Map.of("numerator", exposed, "denominator", selected.size()));
                measures.put("adoption", Map.of("numerator", adopted, "denominator", selected.size()));
                measures.put("databaseToolSuccess", Map.of("numerator", dbSucceeded, "denominator", selected.size()));
                measures.put("falseNoToolsClaim", Map.of("numerator", falseClaims, "denominator", selected.size()));
                measures.put("sqlSuccess", Map.of("numerator", sql, "denominator", selected.size()));
                measures.put("correctionSqlSuccess", Map.of("numerator", correctionSql, "denominator", corrected));
                measures.put("promptTokensKnown", selected.stream().filter(t -> t.promptTokens() != null).count());
                measures.put("promptTokens", selected.stream().filter(t -> t.promptTokens() != null).mapToLong(ExperimentRunner.TrialResult::promptTokens).sum());
                measures.put("completionTokensKnown", selected.stream().filter(t -> t.completionTokens() != null).count());
                measures.put("completionTokens", selected.stream().filter(t -> t.completionTokens() != null).mapToLong(ExperimentRunner.TrialResult::completionTokens).sum());
                measures.put("cacheTokensKnown", selected.stream().filter(t -> t.cacheTokens() != null).count());
                measures.put("cacheTokens", selected.stream().filter(t -> t.cacheTokens() != null).mapToLong(ExperimentRunner.TrialResult::cacheTokens).sum());
                measures.put("wallTimeMs", selected.stream().mapToLong(ExperimentRunner.TrialResult::wallTimeMs).sum());
                measures.put("actualBilledCost", "UNKNOWN");
                strata.put(phase + "/" + caseId + "/" + condition, measures);
            }
            output.put("comparison", strata);
        }
        byte[] summaryBytes = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(output);
        String suffix = Files.exists(directory.resolve("summary.json")) ? "-continuation-" + UUID.randomUUID() : "";
        store.writeChecked(directory.resolve("summary" + suffix + ".json"), summaryBytes);
        store.writeChecked(directory.resolve("final-experiment-report" + suffix + ".md"), ("# Experiment report\n\nInput-token limits are estimates, not provider-enforced hard limits. Estimates use the official offline template and tokenizer with a 20% plus 256-token margin; actual usage is determined by the provider. Cost is reserved using the full model context and maximum output.\n\nShop answers use the V1.1 assertion with the V2 Gold. Strict order evaluation requires an unambiguous status table; other formats require review. Deferred trials remain uncertain and have not been retried.\n\n```json\n" + new String(summaryBytes, StandardCharsets.UTF_8) + "\n```\n").getBytes(StandardCharsets.UTF_8));
        if (stopReason != null) throw new IllegalStateException("Experiment stopped (" + stopReason + "); evidence and partial report preserved");
    }

    private static String requireEnvironment(String name) {
        String value = System.getenv(name); if (value == null || value.isBlank()) throw new IllegalStateException("Required environment variable is missing: " + name); return value;
    }

    private static void runSupplemental(Path run, ExperimentResultStore parentStore, ObjectMapper mapper, byte[] key,
            PersistentBudget budget, ExperimentRunner.TrialSpec original, ToolRegistry registry, SkillLoader loader,
            String apiKey, String password, String base, String fingerprint) throws Exception {
        String originalId = original.trialId();
        Path deferral = run.resolve("recovery").resolve("deferred-" + originalId + ".json");
        Path originalBudgetBackup = run.resolve("recovery").resolve("budget-before-" + originalId + ".json");
        if (!parentStore.verifyChecked(deferral) || !parentStore.verifyChecked(originalBudgetBackup) || parentStore.state(originalId) != ExperimentResultStore.State.UNCERTAIN) throw new IllegalStateException("Original deferred trial evidence is unavailable");
        var deferralRecord = mapper.readTree(deferral.toFile());
        if (!originalId.equals(deferralRecord.path("trialId").asText()) || !"DEFER_WITHOUT_RETRY".equals(deferralRecord.path("action").asText()) || !sha256(Files.readAllBytes(originalBudgetBackup)).equals(deferralRecord.path("priorBudgetSha256").asText())) throw new IllegalStateException("Original deferral record is invalid");
        var prior = budget.snapshot();
        if (prior.activeTrial != null || prior.inFlight || prior.unknown || prior.tripped || prior.attempts >= 4) throw new IllegalStateException("Original run budget is not available for a supplemental attempt");
        var decision = new UncertainTrialManager(run, mapper).decide(originalId, "RETRY_NEW_ATTEMPT", "User authorized one supplemental attempt with 60000 estimated input tokens", true);
        String attemptId = decision.get("attemptId").toString();
        Path directory = run.resolve("attempts").resolve(attemptId);
        Files.createDirectories(directory.getParent()); Files.createDirectory(directory);
        var store = new ExperimentResultStore(directory, mapper, key);
        var attemptManifest = mapper.createObjectNode(); attemptManifest.put("attemptId", attemptId); attemptManifest.put("originalTrialId", originalId);
        attemptManifest.put("caseId", original.caseId()); attemptManifest.put("group", original.group()); attemptManifest.put("inputEstimateLimit", 60_000);
        attemptManifest.put("duplicateCostConfirmed", true); attemptManifest.putObject("protection").put("snapshotKind", "ENCRYPTED_REDACTED");
        store.writeChecked(directory.resolve("manifest.json"), mapper.writeValueAsBytes(attemptManifest));
        Path budgetBefore = run.resolve("recovery").resolve("budget-before-attempt-" + attemptId + ".json");
        if (!parentStore.verifyChecked(run.resolve("budget/state.json"))) throw new IOException("Run budget checksum mismatch");
        parentStore.writeChecked(budgetBefore, Files.readAllBytes(run.resolve("budget/state.json")));
        var phase = new java.util.concurrent.atomic.AtomicReference<>("ATTEMPT_START");
        try {
            budget.beginSupplementalAttempt(attemptId); store.markStarted(attemptId);
            store.writeChecked(directory.resolve("running.json"), mapper.writeValueAsBytes(Map.of("attemptId", attemptId, "originalTrialId", originalId, "status", "RUNNING", "timestamp", java.time.Instant.now().toString())));
            var recorder = new LlmExchangeRecorder(store, attemptId, new ProtectedSnapshotStore(store, key));
            var holder = new java.util.concurrent.atomic.AtomicReference<PersistentBudgetedLlmClient>();
            var callCounter = new java.util.concurrent.atomic.AtomicInteger();
            var builder = RestClient.builder().requestInterceptor((request, body, execution) -> {
                phase.set("TOKEN_COUNT"); long raw = countInputTokens(body); long estimate = Math.addExact(raw, Math.addExact((raw + 4) / 5, 256));
                int callNo = callCounter.incrementAndGet(); phase.set("BUDGET_RESERVATION");
                try { holder.get().reserveSerialized(estimate); } catch (IllegalStateException e) { throw new IllegalStateException(e.getMessage() + "; callNo=" + callNo + "; localTokens=" + raw + "; estimatedTokens=" + estimate, e); }
                phase.set("ESTIMATE_PERSISTENCE"); store.writeChecked(directory.resolve("snapshots").resolve(attemptId).resolve("llm-" + callNo + "-estimate.json"), mapper.writeValueAsBytes(Map.of("trialId", attemptId, "callNo", callNo, "localTokens", raw, "estimatedTokens", estimate, "kind", "ESTIMATE_NOT_HARD_LIMIT")));
                phase.set("HTTP_EXCHANGE"); var response = execution.execute(request, body); phase.set("AGENT_RUNTIME"); return response;
            }).requestInterceptor(recorder);
            var http = new OpenAiCompatibleLlmClient(apiKey, base, "deepseek-flash", builder, true);
            var client = new PersistentBudgetedLlmClient(http, budget, attemptId, true); holder.set(client);
            com.example.harness.llm.LlmClient checked = request -> { try { verifyDataset(password, fingerprint); } catch (Exception e) { throw new IllegalStateException("Dataset verification failed", e); } return client.complete(request); };
            String prompt = null; for (var c : mapper.readTree(Path.of("evaluation/cases.json").toFile()).path("cases")) if (original.caseId().equals(c.path("caseId").asText())) prompt = c.path("prompt").asText();
            if (prompt == null || prompt.isBlank()) throw new IllegalStateException("Original case prompt missing");
            String system = Files.readString(Path.of("src/main/resources/prompts/system.md"), StandardCharsets.UTF_8).trim();
            var profile = AgentExecutionProfile.forGroup(original.group());
            var runtime = new ExperimentAgentRuntime(checked, new ExperimentToolExecutor(new ToolExecutor(registry, mapper)), new ScopedToolSet(registry, profile), new SkillProvisioner(loader, Path.of("skills")), mapper, store);
            long started = System.nanoTime(); phase.set("AGENT_RUNTIME"); var result = runtime.run(attemptId, profile, system, prompt);
            phase.set("ATTEMPT_EVIDENCE"); Path snapshots = directory.resolve("snapshots").resolve(attemptId);
            store.writeSensitiveChecked(snapshots.resolve("skill-events.json"), mapper.writeValueAsBytes(store.readSkillEvents(attemptId).stream().map(e -> e.path("event")).toList()));
            List<TokenUsage> usage = new ArrayList<>(); for (var exchange : recorder.exchanges()) usage.add(TokenUsage.parse(exchange.responseBody()));
            Map<String,Object> totals = new LinkedHashMap<>(); totals.put("calls", usage); totals.put("promptTokens", TokenUsage.total(usage, TokenUsage::prompt)); totals.put("completionTokens", TokenUsage.total(usage, TokenUsage::completion)); totals.put("reasoningTokens", TokenUsage.total(usage, TokenUsage::reasoning)); totals.put("cacheReadTokens", TokenUsage.total(usage, TokenUsage::cacheRead)); totals.put("cacheMissTokens", TokenUsage.total(usage, TokenUsage::cacheMiss)); totals.put("cacheWriteTokens", TokenUsage.total(usage, TokenUsage::cacheWrite));
            store.writeSensitiveChecked(snapshots.resolve("token-usage.json"), mapper.writeValueAsBytes(totals));
            var gold = mapper.readTree(Path.of("evaluation/datapilot-test-20261202-v2/gold.json").toFile());
            String status = "order-status-october-2026".equals(original.caseId()) ? new SkillAblationEvaluator().strictOrderStatus(result.answer(), gold.path("cases").path(original.caseId())) : "REVIEW_REQUIRED";
            var outcome = new ExperimentRunner.TrialResult(attemptId, "COMPLETED", original.group(), original.caseId(), result.answer(), (System.nanoTime()-started)/1_000_000, asInteger(TokenUsage.total(usage, TokenUsage::prompt)), asInteger(TokenUsage.total(usage, TokenUsage::completion)), asInteger(TokenUsage.total(usage, TokenUsage::reasoning)), asInteger(TokenUsage.total(usage, TokenUsage::cacheRead)), result.toolEvents(), status);
            store.complete(attemptId, outcome);
            if (store.state(attemptId) != ExperimentResultStore.State.COMPLETED) throw new IOException("Attempt evidence failed verification");
            budget.endTrial(attemptId);
            store.writeChecked(directory.resolve("completed.json"), mapper.writeValueAsBytes(Map.of("attemptId", attemptId, "originalTrialId", originalId, "status", "COMPLETED", "answerStatus", status, "timestamp", java.time.Instant.now().toString())));
            System.out.println("Supplement completed: " + attemptId + " for " + originalId + "; answer=" + status);
        } catch (Exception e) {
            recordTrialFailure(store, attemptId, phase.get(), e, apiKey, password, Base64.getEncoder().encodeToString(key));
            throw new IllegalStateException("Supplemental attempt stopped; encrypted evidence retained");
        }
    }

    static void recordTrialFailure(ExperimentResultStore store, String trialId, String stage, Throwable failure, String... secrets) throws IOException {
        var buffer = new java.io.StringWriter(); failure.printStackTrace(new java.io.PrintWriter(buffer));
        String message = String.valueOf(failure.getMessage()); String trace = buffer.toString();
        for (String secret : secrets) if (secret != null && !secret.isEmpty()) { message = message.replace(secret, "[REDACTED]"); trace = trace.replace(secret, "[REDACTED]"); }
        message = message.replaceAll("(?i)(authorization|cookie|password|api[_-]?key)\\s*[:=]\\s*[^\\s,;]+", "$1=[REDACTED]");
        trace = trace.replaceAll("(?i)(authorization|cookie|password|api[_-]?key)\\s*[:=]\\s*[^\\s,;]+", "$1=[REDACTED]");
        Map<String,Object> diagnostic = new LinkedHashMap<>(); diagnostic.put("trialId", trialId); diagnostic.put("stage", stage);
        diagnostic.put("timestamp", java.time.Instant.now().toString()); diagnostic.put("type", failure.getClass().getName()); diagnostic.put("message", message); diagnostic.put("stackTrace", trace);
        Path target = store.directory().resolve("diagnostics").resolve(trialId + "-" + UUID.randomUUID() + ".json");
        store.writeSensitiveChecked(target, new ObjectMapper().writeValueAsBytes(diagnostic));
    }

    private static long countInputTokens(byte[] body) throws IOException {
        Path encoding = Path.of("scripts/evaluation/deepseek-v41/encoding.py");
        Path tokenizer = Path.of("scripts/evaluation/deepseek-v41/tokenizer.json");
        if (!"13231c592e958fb39e2af6001dae69d90e7a36b265702b9b390236fb387599e2".equals(sha256(Files.readAllBytes(encoding)))
                || !"c90dfa01249db1be4245780a052ede752e1361c612ac6d08e2bdada7d599476b".equals(sha256(Files.readAllBytes(tokenizer)))) throw new IOException("Offline tokenizer files changed");
        String script = """
                import json,sys,copy
                sys.path.insert(0, 'scripts/evaluation/deepseek-v41')
                import encoding
                import tokenizers
                if tokenizers.__version__ != '0.22.2': raise ValueError('tokenizers version')
                body=json.load(sys.stdin)
                if set(body)-{'model','messages','tools','tool_choice','max_tokens'} or body.get('model')!='deepseek-flash': raise ValueError('unsupported request')
                messages=copy.deepcopy(body['messages'])
                if not messages or messages[0].get('role')!='system': raise ValueError('missing system')
                for message in messages:
                    if set(message)-{'role','content','reasoning_content','tool_calls','tool_call_id'} or message.get('role') not in {'system','user','assistant','tool'}: raise ValueError('unsupported message')
                    if message.get('content') is not None and not isinstance(message['content'],str): raise ValueError('non-text message')
                if body.get('tools'):
                    if body.get('tool_choice')!='auto': raise ValueError('unsupported tool choice')
                    messages[0]['tools']=body['tools']
                prompt,media=encoding.encode_messages(messages,thinking_mode='thinking',reasoning_effort=75,return_multi_modal_data=True)
                if media['images']: raise ValueError('images unsupported')
                tokenizer=tokenizers.Tokenizer.from_file('scripts/evaluation/deepseek-v41/tokenizer.json')
                print(len(tokenizer.encode(prompt,add_special_tokens=False).ids))
                """;
        var builder = new ProcessBuilder("python", "-c", script); builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().put("PYTHONUTF8", "1");
        for (String secret : List.of("DEEPSEEK_API_KEY", "DATAPILOT_DB_PASSWORD", "DATAPILOT_SNAPSHOT_KEY", "MYSQL_PWD")) builder.environment().remove(secret);
        var process = builder.start();
        try {
            try (var input = process.getOutputStream()) { input.write(body); }
            if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) { process.destroyForcibly(); throw new IOException("Offline tokenizer timed out"); }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).trim();
            if (process.exitValue() != 0 || !output.matches("[0-9]+")) throw new IOException("Offline tokenizer failed or request is unsupported");
            return Long.parseLong(output);
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("Offline tokenizer interrupted", e); }
    }

    private static void verifyDataset(String password, String expected) throws IOException, InterruptedException {
        var command = new ProcessBuilder("mysqldump", "--no-defaults", "-h", "127.0.0.1", "-u", "datapilot_pilot", "--default-character-set=utf8mb4", "--no-create-info", "--skip-comments", "--skip-dump-date", "--order-by-primary", "--skip-extended-insert", "--complete-insert", "--skip-lock-tables", "--no-tablespaces", "--skip-triggers", "--set-gtid-purged=OFF", "datapilot_test");
        command.environment().put("MYSQL_PWD", password); command.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = command.start(); byte[] bytes = process.getInputStream().readAllBytes();
        byte[] normalized = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8);
        if (process.waitFor() != 0 || !expected.equals(sha256(normalized))) throw new IOException("Dataset fingerprint mismatch or dump failed");
    }

    private static Integer asInteger(Long value) { return value == null ? null : Math.toIntExact(value); }

    static ExperimentRunner.TrialResult runMockTrial(ExperimentRunner.TrialSpec trial, ExperimentResultStore store,
            ObjectMapper mapper, SkillLoader loader, ToolRegistry registry, ExperimentToolExecutor executor,
            String system, String prompt) throws IOException {
        return runMockTrial(trial, store, mapper, loader, registry, executor, system, prompt, null, null);
    }

    static ExperimentRunner.TrialResult runMockTrial(ExperimentRunner.TrialSpec trial, ExperimentResultStore store,
            ObjectMapper mapper, SkillLoader loader, ToolRegistry registry, ExperimentToolExecutor executor,
            String system, String prompt, PersistentBudget budget, ProtectedSnapshotStore protectedStore) throws IOException {
        long started = System.nanoTime(); var profile = AgentExecutionProfile.forGroup(trial.group());
        try (var server = new SyntheticServer(profile)) {
            var recorder = protectedStore == null ? new LlmExchangeRecorder(store, trial.trialId(), true) : new LlmExchangeRecorder(store, trial.trialId(), protectedStore);
            var rawClient = new OpenAiCompatibleLlmClient("SYNTHETIC-TRANSPORT-KEY", server.url(), "synthetic-mock", RestClient.builder().requestInterceptor(recorder), true);
            com.example.harness.llm.LlmClient client = budget == null ? rawClient : new PersistentBudgetedLlmClient(rawClient, budget, trial.trialId());
            var runtime = new ExperimentAgentRuntime(client, executor, new ScopedToolSet(registry, profile), new SkillProvisioner(loader, Path.of("skills")), mapper, store);
            var result = runtime.run(trial.trialId(), profile, system, prompt);
            if (protectedStore != null) {
                var received = server.requestHashes();
                var responses = server.responseHashes();
                if (received.size() != recorder.exchanges().size()) throw new IOException("Mock server request count mismatch");
                if (responses.size() != received.size()) throw new IOException("Mock server response count mismatch");
                for (int i = 0; i < received.size(); i++) {
                    if (!received.get(i).equals(sha256(recorder.exchanges().get(i).requestBody()))) throw new IOException("Mock request body mismatch");
                    if (!responses.get(i).equals(sha256(recorder.exchanges().get(i).responseBody()))) throw new IOException("Mock response body mismatch");
                }
                store.writeChecked(store.directory().resolve("snapshots").resolve(trial.trialId()).resolve("http-evidence.json"), mapper.writeValueAsBytes(Map.of("transport", "LOCAL_SYNTHETIC_HTTP", "requestsReceived", received.size(), "requestSha256", received, "responseSha256", responses)));
            }
            Path snapshots = store.directory().resolve("snapshots").resolve(trial.trialId());
            store.writeSensitiveChecked(snapshots.resolve("skill-events.json"), mapper.writeValueAsBytes(store.readSkillEvents(trial.trialId()).stream().map(e -> e.path("event")).toList()));
            List<TokenUsage> usage = new ArrayList<>();
            for (var exchange : recorder.exchanges()) usage.add(TokenUsage.parse(exchange.responseBody()));
            Map<String, Object> totals = new LinkedHashMap<>();
            totals.put("convention", "OPENAI_CHAT_COMPLETIONS"); totals.put("calls", usage);
            totals.put("promptTokens", TokenUsage.total(usage, TokenUsage::prompt)); totals.put("completionTokens", TokenUsage.total(usage, TokenUsage::completion));
            totals.put("reasoningTokens", TokenUsage.total(usage, TokenUsage::reasoning)); totals.put("cacheReadTokens", TokenUsage.total(usage, TokenUsage::cacheRead));
            totals.put("cacheMissTokens", TokenUsage.total(usage, TokenUsage::cacheMiss));
            totals.put("cacheWriteTokens", TokenUsage.total(usage, TokenUsage::cacheWrite));
            store.writeSensitiveChecked(snapshots.resolve("token-usage.json"), mapper.writeValueAsBytes(totals));
            return new ExperimentRunner.TrialResult(trial.trialId(), "COMPLETED", trial.group(), trial.caseId(), result.answer(),
                    (System.nanoTime() - started) / 1_000_000, asInteger(TokenUsage.total(usage, TokenUsage::prompt)),
                    asInteger(TokenUsage.total(usage, TokenUsage::completion)), asInteger(TokenUsage.total(usage, TokenUsage::reasoning)),
                    asInteger(TokenUsage.total(usage, TokenUsage::cacheRead)), result.toolEvents());
        }
    }

    private static void verifyProtectedSnapshots(ExperimentResultStore store, ProtectedSnapshotStore protectedStore, String id, ObjectMapper mapper) throws IOException {
        var trial = mapper.readTree(store.readSensitive(store.directory().resolve("trials").resolve(id + ".json")));
        int last = 0; for (var event : trial.path("toolEvents")) last = Math.max(last, event.path("round").asInt());
        try {
            for (int i = 1; i <= last + 1; i++) for (String kind : List.of("request", "response", "metadata"))
                protectedStore.read(id + "-llm-" + i + "-" + kind, ProtectedSnapshotStore.Classification.REDACTED);
        } catch (java.security.GeneralSecurityException e) { throw new IOException("Protected snapshot authentication failed", e); }
    }

    private static String sha256(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    /** Instantiate real definitions without opening a DataSource connection. */
    public static ToolRegistry productionDefinitions(ObjectMapper mapper, SkillLoader loader) {
        var properties = new DatabaseToolProperties();
        var policy = new SensitiveFieldPolicy(properties);
        var mapping = new DatabaseResultSetMapper(mapper, properties);
        return new ToolRegistry(List.of(new ListTablesTool(null, mapper), new DescribeTableTool(null, mapper),
                new SearchSchemaTool(null, mapper), new SampleTableDataTool(null, mapper, policy, mapping),
                new ExecuteReadonlySqlTool(null, mapper), new LoadSkillTool(loader)));
    }

    static ToolRegistry syntheticRegistry(ToolRegistry source, SkillLoader loader) {
        List<AgentTool> tools = new ArrayList<>();
        for (var definition : source.listDefinitions()) {
            if (definition.name().equals("load_skill")) { tools.add(new LoadSkillTool(loader)); continue; }
            tools.add(new AgentTool() {
                public ToolDefinition definition() { return definition; }
                public ToolResult execute(ToolInvocation invocation) { return ToolResult.success("{\"synthetic\":true,\"tables\":[\"example_table\"]}"); }
            });
        }
        return new ToolRegistry(tools);
    }

    private static final class SyntheticServer implements AutoCloseable {
        private final HttpServer server;
        private final List<String> hashes = new ArrayList<>();
        private final List<String> responseHashes = new ArrayList<>();
        SyntheticServer(AgentExecutionProfile profile) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            AtomicInteger count = new AtomicInteger();
            server.createContext("/chat/completions", exchange -> {
                byte[] requestBytes = exchange.getRequestBody().readAllBytes();
                synchronized (hashes) { hashes.add(sha256(requestBytes)); }
                ExperimentTestHook.pause("sent");
                int round = count.incrementAndGet();
                boolean progressive = profile.skillMode() == SkillProvisionMode.PROGRESSIVE_DISCLOSURE;
                String response;
                if (progressive && round == 1) response = call("load_skill", "{\\\"name\\\":\\\"database-exploration\\\"}", "skill");
                else if (round == (progressive ? 2 : 1)) response = call("list_tables", "{}", "db");
                else response = "{\"model\":\"synthetic-mock\",\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"completion_tokens_details\":{\"reasoning_tokens\":2},\"prompt_tokens_details\":{\"cached_tokens\":3}},\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"Synthetic mock result; not a business answer.\"}}]}";
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                synchronized (responseHashes) { responseHashes.add(sha256(bytes)); }
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                try (var out = exchange.getResponseBody()) { out.write(bytes); }
            });
            server.start();
        }
        String url() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
        List<String> requestHashes() { synchronized (hashes) { return List.copyOf(hashes); } }
        List<String> responseHashes() { synchronized (responseHashes) { return List.copyOf(responseHashes); } }
        public void close() { server.stop(0); }
        private static String call(String tool, String arguments, String id) {
            return "{\"model\":\"synthetic-mock\",\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"completion_tokens_details\":{\"reasoning_tokens\":2},\"prompt_tokens_details\":{\"cached_tokens\":3}},\"choices\":[{\"finish_reason\":\"tool_calls\",\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"" + id + "\",\"type\":\"function\",\"function\":{\"name\":\"" + tool + "\",\"arguments\":\"" + arguments + "\"}}]}}]}";
        }
    }
}

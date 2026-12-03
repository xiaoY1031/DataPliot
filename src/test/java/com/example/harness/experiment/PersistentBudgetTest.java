package com.example.harness.experiment;

import com.example.harness.experiment.readiness.*;
import com.example.harness.llm.model.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class PersistentBudgetTest {
    @Test void comparisonContinuesOriginalCountersAndFailsClosed(@TempDir Path root) throws Exception {
        var limits = new BudgetLimits(1, 1, 3, 100_000, 1000, 101_000, 2, Duration.ofMinutes(1), Duration.ofMinutes(5));
        var budget = new PersistentBudget(new ExperimentResultStore(root, new ObjectMapper()), limits, 100, 8_000_000_000L);
        budget.beginTrial("original", false); budget.reserveEstimated("original", 1, 10); budget.response("original", 1, 10L, 2L, 0L, 10L); budget.endTrial("original");
        budget.beginComparisonTrial("comparison-one", "batch"); budget.reserveEstimated("comparison-one", 1, 10);
        budget.response("comparison-one", 1, 10L, 2L, 0L, 10L); budget.endTrial("comparison-one");
        assertEquals(2, budget.snapshot().requests); assertEquals(1, budget.snapshot().trials); assertEquals(1, budget.snapshot().comparisonTrials);
        assertThrows(IllegalStateException.class, () -> budget.beginComparisonTrial("other", "different-batch"));
        budget.beginComparisonTrial("comparison-two", "batch"); budget.reserveEstimated("comparison-two", 1, 10);
        budget.response("comparison-two", 1, null, null); budget.endTrial("comparison-two");
        assertThrows(IllegalStateException.class, () -> budget.beginComparisonTrial("comparison-three", "batch"));
    }
    @Test void diagnosticSharesOriginalCostAndCannotRepeat(@TempDir Path root) throws Exception {
        var limits = new BudgetLimits(1, 1, 8, 100_000, 20_000, 120_000, 8, Duration.ofMinutes(1), Duration.ofMinutes(5));
        var store = new ExperimentResultStore(root, new ObjectMapper());
        var budget = new PersistentBudget(store, limits, 2048, 8_000_000_000L);
        budget.beginTrial("original", false); budget.reserveEstimated("original", 1, 100);
        budget.response("original", 1, 100L, 10L, 0L, 100L); budget.endTrial("original");
        long before = budget.snapshot().costUpperBoundNanos;
        budget.beginDiagnosticTrial("diagnostic");
        assertEquals(1, budget.snapshot().trials);
        assertThrows(IllegalStateException.class, () -> budget.reserveEstimated("diagnostic", 1, 30_001));
        budget.reserveEstimated("diagnostic", 1, 100);
        budget.response("diagnostic", 1, 100L, 10L, 0L, 100L); budget.endTrial("diagnostic");
        var restored = new PersistentBudget(store, limits, 2048, 8_000_000_000L);
        assertTrue(restored.snapshot().costUpperBoundNanos > before);
        assertEquals(2, restored.snapshot().requests);
        assertEquals(1, restored.snapshot().trials);
        assertThrows(IllegalStateException.class, () -> restored.beginDiagnosticTrial("second"));
        restored.beginDiagnosticTrial("order", "order-status-october-2026");
        assertEquals("diagnostic", restored.snapshot().diagnosticTrialId);
        assertEquals("order", restored.snapshot().orderDiagnosticTrialId);
        assertEquals(30_000, restored.snapshot().trialInputLimit);
        assertThrows(IllegalStateException.class, () -> restored.reserveEstimated("order", 1, 30_001));
        restored.reserveEstimated("order", 1, 100);
        restored.response("order", 1, 100L, 10L, 0L, 100L); restored.endTrial("order");
        assertEquals(3, restored.snapshot().requests);
        assertEquals(1, restored.snapshot().trials);
        assertThrows(IllegalStateException.class, () -> restored.beginDiagnosticTrial("order-again", "order-status-october-2026"));
        long beforeV2 = restored.snapshot().costUpperBoundNanos;
        restored.beginOrderEvidenceV2DiagnosticTrial("order-v2");
        assertEquals("order", restored.snapshot().orderDiagnosticTrialId);
        assertEquals("order-v2", restored.snapshot().orderEvidenceV2DiagnosticTrialId);
        assertEquals(30_000, restored.snapshot().trialInputLimit);
        assertThrows(IllegalStateException.class, () -> restored.reserveEstimated("order-v2", 1, 30_001));
        restored.reserveEstimated("order-v2", 1, 100);
        restored.response("order-v2", 1, 100L, 10L, 0L, 100L); restored.endTrial("order-v2");
        var afterV2 = new PersistentBudget(store, limits, 2048, 8_000_000_000L);
        assertTrue(afterV2.snapshot().costUpperBoundNanos > beforeV2);
        assertEquals(1, afterV2.snapshot().trials);
        assertThrows(IllegalStateException.class, () -> afterV2.beginOrderEvidenceV2DiagnosticTrial("order-v2-again"));
    }
    @Test void diagnosticRunnerUsesSharedLedgerAndStoresSeparateResult(@TempDir Path root) throws Exception {
        var limits = new BudgetLimits(1, 1, 8, 100_000, 20_000, 120_000, 8, Duration.ofMinutes(1), Duration.ofMinutes(5));
        var mapper = new ObjectMapper();
        var original = new ExperimentResultStore(root.resolve("original"), mapper);
        var budget = new PersistentBudget(original, limits, 2048, 8_000_000_000L);
        budget.beginTrial("original-trial", false); budget.endTrial("original-trial");
        var smoke = new ExperimentResultStore(root.resolve("smoke"), mapper);
        var spec = new ExperimentRunner.TrialSpec("smoke-trial", "shop-count", 1, "D");
        new ExperimentRunner().execute(List.of(spec), smoke, trial -> {
            try {
                budget.reserveEstimated(trial.trialId(), 1, 100); budget.response(trial.trialId(), 1, 100L, 10L, 0L, 100L);
                for (String kind : List.of("request", "response", "metadata")) smoke.writeAtomic(root.resolve("smoke/snapshots/smoke-trial/llm-1-" + kind + ".json"), "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
            return new ExperimentRunner.TrialResult(trial.trialId(), "COMPLETED", "D", "shop-count", "12", 1, 100, 10, null, null, List.of());
        }, budget, java.util.Set.of(), true);
        assertEquals(ExperimentResultStore.State.COMPLETED, smoke.state("smoke-trial"));
        assertEquals(1, budget.snapshot().trials);
        assertEquals(1, budget.snapshot().requests);
        assertEquals("smoke-trial", budget.snapshot().diagnosticTrialId);
        assertFalse(java.nio.file.Files.exists(root.resolve("smoke/budget/state.json")));
        assertThrows(IllegalStateException.class, () -> budget.beginDiagnosticTrial("another"));
    }
    @Test void supplementalAttemptUsesOriginalLedgerWithSixtyThousandLimit(@TempDir Path root) throws Exception {
        var limits = new BudgetLimits(1, 1, 8, 200_000, 20_000, 220_000, 8, Duration.ofMinutes(1), Duration.ofMinutes(5));
        var store = new ExperimentResultStore(root, new ObjectMapper());
        var budget = new PersistentBudget(store, limits, 2048, 8_000_000_000L);
        budget.beginTrial("original", false); budget.reserveEstimated("original", 1, 100); budget.response("original", 1, 100L, 10L, 0L, 100L); budget.endTrial("original");
        budget.beginSupplementalAttempt("attempt-1");
        budget.reserveEstimated("attempt-1", 1, 50_000); budget.response("attempt-1", 1, 40_000L, 100L, 0L, 40_000L);
        assertThrows(IllegalStateException.class, () -> budget.reserveEstimated("attempt-1", 2, 20_001));
        assertEquals(1, budget.snapshot().trials); assertEquals(1, budget.snapshot().attempts);
        assertEquals(2, budget.snapshot().requests); assertEquals(40_100, budget.snapshot().prompt);
        assertEquals(60_000, budget.snapshot().trialInputLimit);
    }
    @Test void explicitlyDeferredTrialIsNotRetriedAndBudgetIsNotReset(@TempDir Path root) throws Exception {
        var store = new ExperimentResultStore(root, new ObjectMapper());
        var budget = new PersistentBudget(store, limits(), 5);
        budget.beginTrial("one", false); store.markStarted("one"); budget.reserve("one", 1);
        assertThrows(IllegalStateException.class, () -> budget.deferSettledTrial("one"));
        budget.response("one", 1, 10L, 3L); budget.deferSettledTrial("one");
        var calls = new AtomicInteger();
        store.markStarted("prior");
        var schedule = List.of(new ExperimentRunner.TrialSpec("prior", "shop-count", 1, "C"), new ExperimentRunner.TrialSpec("one", "shop-count", 1, "A"), new ExperimentRunner.TrialSpec("two", "shop-count", 1, "B"));
        new ExperimentRunner().execute(schedule, store, trial -> {
            calls.incrementAndGet(); assertEquals("two", trial.trialId());
            try { budget.reserve("two", 1); budget.response("two", 1, 10L, 3L); } catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
            return new ExperimentRunner.TrialResult("two", "COMPLETED", "B", "shop-count", "ok", 1, 10, 3, null, null, List.of());
        }, budget, java.util.Set.of("prior", "one"));
        assertEquals(1, calls.get()); assertEquals(ExperimentResultStore.State.UNCERTAIN, store.state("one"));
        assertEquals(ExperimentResultStore.State.UNCERTAIN, store.state("prior"));
        assertEquals(2, budget.snapshot().requests); assertEquals(20, budget.snapshot().prompt); assertEquals(2, budget.snapshot().trials);
    }
    @Test void settledCacheUsageReleasesUnusedPeakReservation(@TempDir Path root) throws Exception {
        var limits = new BudgetLimits(1, 1, 3, 100_000, 1_000, 101_000, 3, Duration.ofMinutes(1), Duration.ofMinutes(5));
        var budget = new PersistentBudget(new ExperimentResultStore(root, new ObjectMapper()), limits, 100, 2_185_000_000L);
        budget.beginTrial("trial", false);
        budget.reserve("trial", 1);
        budget.response("trial", 1, 50_000L, 10L, 10_000L, 40_000L);
        assertEquals(80_480_000L, budget.snapshot().peakCostNanos);
        assertDoesNotThrow(() -> budget.reserve("trial", 2));
    }
    @Test void estimatesDoNotReduceCostReservationAndActualUsageStopsTrial(@TempDir Path root) throws Exception {
        var limits = new BudgetLimits(1, 1, 3, 100_000, 1_000, 101_000, 3, Duration.ofMinutes(1), Duration.ofMinutes(5));
        var budget = new PersistentBudget(new ExperimentResultStore(root, new ObjectMapper()), limits, 100, 8_000_000_000L);
        budget.beginTrial("trial", false);
        budget.reserveEstimated("trial", 1, 100);
        assertEquals(2_097_952_000L, budget.snapshot().pendingCostNanos);
        budget.response("trial", 1, 30_000L, 10L, 0L, 30_000L);
        assertFalse(budget.snapshot().unknown);
        assertTrue(budget.snapshot().tripped);
        assertThrows(IllegalStateException.class, () -> budget.reserveEstimated("trial", 2, 100));
    }
    @Test void validatedInputBoundIncludesEarlierTrialUsage(@TempDir Path root) throws Exception {
        var limits = new BudgetLimits(1, 1, 3, 40_000, 1_000, 41_000, 3, Duration.ofMinutes(1), Duration.ofMinutes(5));
        var ledger = new PersistentBudget(new ExperimentResultStore(root, new ObjectMapper()), limits, 100, 8_000_000_000L);
        ledger.beginTrial("trial", false);
        ledger.reserve("trial", 1, 19_000L);
        ledger.response("trial", 1, 19_000L, 10L, 0L, 19_000L);
        assertThrows(IllegalStateException.class, () -> ledger.reserve("trial", 2, 11_001L));
        assertEquals(1, ledger.snapshot().requests);
        ledger.reserve("trial", 2, 11_000L);
        ledger.response("trial", 2, 11_000L, 10L, 0L, 11_000L);
        assertEquals(30_000L, ledger.snapshot().trialPrompt);
    }
    @Test void eightYuanStopReservesConservativePeakCostBeforeSend(@TempDir Path root) throws Exception {
        var limits = new BudgetLimits(1, 1, 8, 5_000_000, 10_000, 5_010_000, 8, Duration.ofMinutes(1), Duration.ofMinutes(5));
        var store = new ExperimentResultStore(root, new ObjectMapper());
        var ledger = new PersistentBudget(store, limits, 100, 8_000_000_000L);
        ledger.beginTrial("trial", false);
        for (int call = 1; call <= 3; call++) { ledger.reserve("trial", call); ledger.response("trial", call, 1_000_000L, 100L, 0L, 1_000_000L); }
        var restored = new PersistentBudget(store, limits, 100, 8_000_000_000L);
        assertEquals(6_002_400_000L, restored.snapshot().costUpperBoundNanos);
        assertThrows(IllegalStateException.class, () -> restored.reserve("trial", 4));
        assertEquals(3, restored.snapshot().requests);
    }
    @Test void peakCostReservationAndSettlementSurviveRestart(@TempDir Path root) throws Exception {
        var limits = new BudgetLimits(2, 1, 3, 1_000_000, 10_000, 1_100_000, 3, Duration.ofMinutes(1), Duration.ofMinutes(5));
        var store = new ExperimentResultStore(root, new ObjectMapper());
        var ledger = new PersistentBudget(store, limits, 100, 2_150_000_000L);
        ledger.beginTrial("one", false); ledger.reserve("one", 1);
        assertEquals(2_097_952_000L, ledger.snapshot().pendingCostNanos);
        ledger.response("one", 1, 50_000L, 10L, 10_000L, 40_000L);
        var restored = new PersistentBudget(store, limits, 100, 2_150_000_000L);
        assertEquals(100_080_000L, restored.snapshot().costUpperBoundNanos);
        assertEquals(80_480_000L, restored.snapshot().peakCostNanos);
        assertTrue(restored.snapshot().peakCostComplete);
        assertThrows(IllegalStateException.class, () -> restored.reserve("one", 2));
    }

    @Test void unknownCacheAccountingUsesUpperBoundAndDoesNotInventActualCost(@TempDir Path root) throws Exception {
        var limits = new BudgetLimits(1, 1, 2, 1_000_000, 10_000, 1_100_000, 2, Duration.ofMinutes(1), Duration.ofMinutes(5));
        var ledger = new PersistentBudget(new ExperimentResultStore(root, new ObjectMapper()), limits, 100, 8_000_000_000L);
        ledger.beginTrial("one", false); ledger.reserve("one", 1); ledger.response("one", 1, 10L, 3L, null, null);
        assertFalse(ledger.snapshot().peakCostComplete);
        assertEquals(44_000L, ledger.snapshot().costUpperBoundNanos);
        assertNull(ledger.snapshot().peakCostNanos);
    }

    @Test void budgetedClientSettlesDeepSeekCacheUsage(@TempDir Path root) throws Exception {
        var limits = new BudgetLimits(1, 1, 2, 1_000_000, 10_000, 1_100_000, 2, Duration.ofMinutes(1), Duration.ofMinutes(5));
        var ledger = new PersistentBudget(new ExperimentResultStore(root, new ObjectMapper()), limits, 100, 8_000_000_000L);
        ledger.beginTrial("one", false);
        var client = new PersistentBudgetedLlmClient(request -> {
            assertEquals(100, request.maxOutputTokens());
            return new LlmResponse(LlmMessage.assistant("ok", List.of()), "stop", "mock", new LlmUsage(50_000, 10, 50_010, 10_000, 40_000));
        }, ledger, "one");
        client.complete(new LlmRequest(List.of(), List.of()));
        assertEquals(80_480_000L, ledger.snapshot().peakCostNanos);
        assertEquals(100_080_000L, ledger.snapshot().costUpperBoundNanos);
    }
    private BudgetLimits limits() { return new BudgetLimits(3, 2, 2, 100, 20, 100, 2, Duration.ofMinutes(2), Duration.ofMinutes(5)); }
    @Test void runnerAndRuntimeClientRestoreBudgetAndStopFurtherRequests(@TempDir Path root) throws Exception {
        var store = new ExperimentResultStore(root, new ObjectMapper()); var budget = new PersistentBudget(store, limits(), 5);
        AtomicInteger calls = new AtomicInteger();
        var trial = new ExperimentRunner.TrialSpec("one", "shop-count", 1, "A");
        new ExperimentRunner().execute(List.of(trial), store, t -> {
            var client = new PersistentBudgetedLlmClient(request -> { calls.incrementAndGet(); return new LlmResponse(LlmMessage.assistant("ok", List.of()), "stop", "mock", new LlmUsage(10, 3, 13)); }, budget, t.trialId());
            client.complete(new LlmRequest(List.of(), List.of())); client.complete(new LlmRequest(List.of(), List.of()));
            return new ExperimentRunner.TrialResult(t.trialId(), "COMPLETED", "A", "shop-count", "ok", 1, 20, 6, null, null, List.of());
        }, budget);
        var restored = new PersistentBudget(store, limits(), 5);
        assertEquals(2, restored.snapshot().requests); assertEquals(20, restored.snapshot().prompt); assertEquals(6, restored.snapshot().completion);
        restored.beginTrial("two", false); assertThrows(IllegalStateException.class, () -> restored.reserve("two", 1));
        assertEquals(2, calls.get());
    }
    @Test void unresolvedAndUnknownUsageFailClosedAfterRestart(@TempDir Path root) throws Exception {
        var store = new ExperimentResultStore(root, new ObjectMapper());
        var budget = new PersistentBudget(store, limits(), 5); budget.beginTrial("one", false); budget.reserve("one", 1);
        var restored = new PersistentBudget(store, limits(), 5);
        assertTrue(restored.snapshot().inFlight); assertEquals(1, restored.snapshot().requests);
        assertThrows(IllegalStateException.class, () -> restored.reserve("one", 2));
        assertThrows(IllegalStateException.class, () -> restored.beginTrial("two", false));
        restored.response("one", 1, null, 2L);
        assertTrue(new PersistentBudget(store, limits(), 5).snapshot().unknown);
        assertThrows(IllegalStateException.class, () -> restored.reserve("one", 2));
    }
    @Test void processKilledAfterHttpSendRetainsReservation(@TempDir Path root) throws Exception {
        try (var watcher = java.nio.file.FileSystems.getDefault().newWatchService()) {
            root.register(watcher, java.nio.file.StandardWatchEventKinds.ENTRY_CREATE);
            var command = List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp", System.getProperty("java.class.path"), BudgetCrashWorker.class.getName(), root.toString());
            Process child = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(root.resolve("worker.log").toFile()).start();
            boolean ready = false; long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(45);
            while (!ready && child.isAlive() && System.nanoTime() < deadline) {
                var key = watcher.poll(5, java.util.concurrent.TimeUnit.SECONDS); if (key == null) continue;
                for (var event : key.pollEvents()) if ("sent.ready".equals(event.context().toString())) ready = true;
                key.reset();
            }
            if (!ready) { child.destroyForcibly(); fail("Mock server did not observe request"); }
            child.toHandle().destroyForcibly(); assertTrue(child.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
        }
        var restored = new PersistentBudget(new ExperimentResultStore(root, new ObjectMapper()), BudgetCrashWorker.limits(), 5);
        assertTrue(restored.snapshot().inFlight); assertEquals(1, restored.snapshot().requests);
        assertThrows(IllegalStateException.class, () -> restored.reserve("trial-1", 2));
    }
}

package com.example.harness.experiment;

import com.example.harness.experiment.readiness.*;
import com.example.harness.llm.OpenAiCompatibleLlmClient;
import com.example.harness.llm.model.LlmRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.springframework.web.client.RestClient;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;

public final class BudgetCrashWorker {
    static BudgetLimits limits() { return new BudgetLimits(1, 1, 2, 100, 20, 100, 2, Duration.ofMinutes(1), Duration.ofMinutes(5)); }
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]); var budget = new PersistentBudget(new ExperimentResultStore(root, new ObjectMapper()), limits(), 5);
        budget.beginTrial("trial-1", false);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            exchange.getRequestBody().readAllBytes(); Files.writeString(root.resolve("sent.ready"), "ready", StandardOpenOption.CREATE_NEW);
            try { new CountDownLatch(1).await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }); server.start();
        var client = new PersistentBudgetedLlmClient(new OpenAiCompatibleLlmClient("synthetic", "http://127.0.0.1:" + server.getAddress().getPort(), "mock", RestClient.builder()), budget, "trial-1");
        client.complete(new LlmRequest(List.of(), List.of()));
    }
}

package com.example.harness.experiment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Child JVM used exclusively for process termination tests. */
public class CrashWorker {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]); String stage = args[1];
        var store = new ExperimentResultStore(root, new ObjectMapper());
        Path manifest = root.resolve("manifest.json");
        if (!Files.exists(manifest)) store.writeChecked(manifest, "{\"runId\":\"crash-test\"}".getBytes());
        if (!store.verifyChecked(manifest)) throw new IllegalStateException("Invalid manifest");
        if (stage.equals("before")) pause(root, stage);
        var state = store.state("trial-1");
        if (state != ExperimentResultStore.State.NOT_STARTED) {
            new ExperimentRunner().execute(java.util.List.of(new ExperimentRunner.TrialSpec("trial-1", "shop-count", 1, "A")), store,
                    trial -> { throw new AssertionError("Completed trial was rerun"); });
            return;
        }
        store.markStarted("trial-1");
        if (stage.equals("running")) pause(root, stage);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (stage.equals("sent")) {
                try { pause(root, stage); } catch (Exception e) { throw new RuntimeException(e); }
            }
            byte[] body = "{\"synthetic\":true}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        Path request = root.resolve("snapshots/trial-1/llm-1-request.json");
        Path response = root.resolve("snapshots/trial-1/llm-1-response.json");
        store.writeChecked(request, "{}".getBytes());
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"))
                .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        var body = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofByteArray()).body();
        store.writeChecked(response, body);
        server.stop(0);
        if (stage.equals("response")) pause(root, stage);
        store.complete("trial-1", Map.of("trialId", "trial-1", "status", "COMPLETED"));
        if (stage.equals("completed")) pause(root, stage);
    }

    private static void pause(Path root, String stage) throws Exception {
        Files.writeString(root.resolve(stage + ".ready"), "ready");
        Thread.sleep(120_000);
    }
}

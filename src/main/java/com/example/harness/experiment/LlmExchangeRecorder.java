package com.example.harness.experiment;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.HttpRequest;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.harness.experiment.security.ProtectedSnapshotStore;
import com.example.harness.experiment.security.SnapshotRedactor;

/** Captures transport bytes only; headers are deliberately never retained. */
public final class LlmExchangeRecorder implements ClientHttpRequestInterceptor {
    private final List<ExchangeSnapshot> exchanges = new ArrayList<>();
    private final ExperimentResultStore store;
    private final String trialId;
    private final ObjectMapper mapper = new ObjectMapper();
    private final ProtectedSnapshotStore protectedStore;

    public LlmExchangeRecorder() { this.store = null; this.trialId = null; this.protectedStore = null; }
    /** Raw payload persistence is restricted to synthetic mock runs. */
    public LlmExchangeRecorder(ExperimentResultStore store, String trialId, boolean syntheticMock) {
        if (!syntheticMock || trialId == null || !trialId.matches("[a-zA-Z0-9-]+")) throw new IllegalArgumentException("Only synthetic mock snapshots are supported");
        this.store = store; this.trialId = trialId; this.protectedStore = null;
    }

    /** Encrypted redacted snapshots are deliberately distinct from exact raw body snapshots. */
    public LlmExchangeRecorder(ExperimentResultStore store, String trialId, ProtectedSnapshotStore protectedStore) {
        if (store == null || protectedStore == null || trialId == null || !trialId.matches("[a-zA-Z0-9-]+")) throw new IllegalArgumentException("Protected recorder configuration required");
        this.store = store; this.trialId = trialId; this.protectedStore = protectedStore;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution) throws IOException {
        long start = System.nanoTime();
        int callNo = exchanges.size() + 1;
        persist(callNo, "request", body);
        transportState(callNo, "TRANSPORT_ATTEMPTED");
        try {
            ClientHttpResponse response = execution.execute(request, body);
            try {
                byte[] responseBody = response.getBody().readAllBytes();
                int status = response.getStatusCode().value();
                persist(callNo, "response", responseBody);
                transportState(callNo, "RESPONSE_RECEIVED");
                metadata(callNo, status, (System.nanoTime() - start) / 1_000_000,
                        status >= 400 ? "HTTP_" + status : null, responseBody);
                ExperimentTestHook.pause("response");
                exchanges.add(new ExchangeSnapshot(body.clone(), responseBody.clone(), status,
                        (System.nanoTime() - start) / 1_000_000, null));
                return new BufferedResponse(response, responseBody);
            } catch (IOException | RuntimeException e) {
                response.close();
                throw e;
            }
        } catch (IOException | RuntimeException e) {
            transportState(callNo, "OUTCOME_UNKNOWN");
            metadata(callNo, null, (System.nanoTime() - start) / 1_000_000, e.getClass().getSimpleName(), null);
            exchanges.add(new ExchangeSnapshot(body.clone(), null, null, (System.nanoTime() - start) / 1_000_000,
                    e.getClass().getSimpleName()));
            throw e;
        }
    }

    public List<ExchangeSnapshot> exchanges() { return List.copyOf(exchanges); }

    private void transportState(int callNo, String state) throws IOException {
        if (store == null) return;
        var fields = Map.of("requestId", trialId + "-" + callNo, "trialId", trialId, "round", callNo, "state", state);
        Path path = store.directory().resolve("snapshots").resolve(trialId).resolve("request-" + callNo + "-" + state + ".json");
        store.writeSensitiveChecked(path, mapper.writeValueAsBytes(fields));
    }

    private void persist(int callNo, String kind, byte[] data) throws IOException {
        if (store == null) return;
        if (protectedStore != null) {
            try {
                var json = mapper.readTree(data);
                if (json == null) throw new IOException("Snapshot body is not valid JSON");
                byte[] redacted = mapper.writeValueAsBytes(new SnapshotRedactor().redact(json));
                protectedStore.write(trialId + "-llm-" + callNo + "-" + kind, redacted, ProtectedSnapshotStore.Classification.REDACTED);
                return;
            } catch (java.security.GeneralSecurityException e) { throw new IOException("Encrypted snapshot write failed", e); }
        }
        Path path = store.directory().resolve("snapshots").resolve(trialId).resolve("llm-" + callNo + "-" + kind + ".json");
        store.writeChecked(path, data);
    }

    private void metadata(int callNo, Integer status, long elapsed, String error, byte[] response) throws IOException {
        if (store == null) return;
        com.fasterxml.jackson.databind.JsonNode root = mapper.createObjectNode();
        if (response != null) {
            try { var parsed = mapper.readTree(response); if (parsed != null) root = parsed; }
            catch (com.fasterxml.jackson.core.JsonProcessingException ignored) { /* Raw response is preserved even when it is not JSON. */ }
        }
        var usage = root.path("usage");
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("trialId", trialId); fields.put("callNo", callNo); fields.put("httpStatus", status);
        fields.put("elapsedMs", elapsed); fields.put("errorType", error); fields.put("snapshotKind", "RAW_SYNTHETIC_MOCK");
        fields.put("model", root.path("model").isTextual() ? root.path("model").asText() : null);
        fields.put("systemFingerprint", root.path("system_fingerprint").isTextual() ? root.path("system_fingerprint").asText() : null);
        fields.put("rawUsageMetadata", usage.isObject() ? usage : null);
        Long hit = number(usage.path("prompt_cache_hit_tokens"));
        Long detailsHit = number(usage.path("prompt_tokens_details").path("cached_tokens"));
        Long miss = number(usage.path("prompt_cache_miss_tokens"));
        Long prompt = number(usage.path("prompt_tokens"));
        if (hit != null && detailsHit != null && !hit.equals(detailsHit)) { hit = null; detailsHit = null; miss = null; }
        if (hit == null) hit = detailsHit;
        if (prompt != null && ((hit != null && hit > prompt) || (miss != null && miss > prompt)
                || (hit != null && miss != null && miss != prompt - hit))) { hit = null; miss = null; }
        fields.put("cacheReadTokens", hit);
        fields.put("cacheMissTokens", miss);
        fields.put("cacheWriteTokens", null);
        fields.put("usageConvention", "OPENAI_CHAT_COMPLETIONS");
        for (String name : List.of("prompt_tokens", "completion_tokens", "reasoning_tokens", "cache_tokens")) {
            var node = usage.path(name);
            if (name.equals("reasoning_tokens") && !node.isNumber()) node = usage.path("completion_tokens_details").path("reasoning_tokens");
            fields.put(name, name.equals("cache_tokens") ? hit : node.isNumber() ? node.longValue() : null);
        }
        if (protectedStore != null) {
            fields.put("snapshotKind", "ENCRYPTED_REDACTED_NOT_REPLAYABLE");
            try {
                var redacted = new SnapshotRedactor().redact(mapper.valueToTree(fields));
                protectedStore.write(trialId + "-llm-" + callNo + "-metadata", mapper.writeValueAsBytes(redacted), ProtectedSnapshotStore.Classification.REDACTED);
            } catch (java.security.GeneralSecurityException e) { throw new IOException("Encrypted metadata write failed", e); }
        } else store.writeChecked(store.directory().resolve("snapshots").resolve(trialId).resolve("llm-" + callNo + "-metadata.json"), mapper.writeValueAsBytes(fields));
    }

    private Long number(com.fasterxml.jackson.databind.JsonNode node) { return node.isIntegralNumber() && node.longValue() >= 0 ? node.longValue() : null; }

    public record ExchangeSnapshot(byte[] requestBody, byte[] responseBody, Integer status, long elapsedMs, String errorType) {
        public ExchangeSnapshot {
            requestBody = requestBody.clone();
            responseBody = responseBody == null ? null : responseBody.clone();
        }
        @Override public byte[] requestBody() { return requestBody.clone(); }
        @Override public byte[] responseBody() { return responseBody == null ? null : responseBody.clone(); }
    }

    private record BufferedResponse(ClientHttpResponse delegate, byte[] body) implements ClientHttpResponse {
        @Override public HttpStatusCode getStatusCode() throws IOException { return delegate.getStatusCode(); }
        @Override public String getStatusText() throws IOException { return delegate.getStatusText(); }
        @Override public void close() { delegate.close(); }
        @Override public InputStream getBody() { return new ByteArrayInputStream(body); }
        @Override public HttpHeaders getHeaders() { return delegate.getHeaders(); }
    }
}

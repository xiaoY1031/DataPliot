package com.example.harness.experiment.readiness;

import com.example.harness.llm.LlmClient;
import com.example.harness.llm.OpenAiCompatibleLlmClient;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import java.net.URI;
import java.time.Duration;

/** Local-only integration probe using the production-compatible protocol converter. */
public final class LocalTransportProbe {
    public LlmClient create(String baseUrl, String model, Duration timeout, String syntheticCredential) {
        URI uri = URI.create(baseUrl);
        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()) || uri.getUserInfo() != null || uri.getPort() < 1)
            throw new IllegalArgumentException("Only an explicit loopback HTTP endpoint is permitted");
        if (model == null || model.isBlank() || timeout == null || timeout.isZero() || timeout.isNegative() || syntheticCredential == null || syntheticCredential.isBlank())
            throw new IllegalArgumentException("Synthetic credential, model and timeout are required");
        var factory = new SimpleClientHttpRequestFactory(); factory.setConnectTimeout(timeout); factory.setReadTimeout(timeout);
        return new OpenAiCompatibleLlmClient(syntheticCredential, baseUrl, model, RestClient.builder().requestFactory(factory));
    }
}

package com.example.harness.experiment.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Locale;
import java.util.Set;

/** Structured-key redaction only; free-text privacy classification remains a separate requirement. */
public final class SnapshotRedactor {
    private static final Set<String> SECRET_KEYS = Set.of("authorization", "proxy_authorization", "cookie", "set_cookie", "api_key", "apikey", "password", "passwd", "secret", "token");
    public JsonNode redact(JsonNode source) {
        JsonNode copy = source.deepCopy();
        visit(copy);
        return copy;
    }
    private void visit(JsonNode node) {
        if (node instanceof ObjectNode object) object.properties().forEach(entry -> {
            String key = entry.getKey().toLowerCase(Locale.ROOT).replace('-', '_');
            if (SECRET_KEYS.contains(key) || key.endsWith("_api_key") || key.endsWith("_password") || key.endsWith("_secret") || key.endsWith("_token")) object.put(entry.getKey(), "[REDACTED]"); else visit(entry.getValue());
        });
        else if (node instanceof ArrayNode array) array.forEach(this::visit);
    }
}

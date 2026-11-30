package com.example.harness.trace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TraceSanitizerTest {

    private final TraceSanitizer sanitizer = new TraceSanitizer();
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void masksSecretsEmailsPhonesAndTokens() {
        String input = "email=a@b.com phone=13800138000 api_key=abc123 token=xyz123 sk-abcdefghijklmn";
        String out = sanitizer.sanitize(input);
        assertFalse(out.contains("a@b.com"));
        assertFalse(out.contains("13800138000"));
        assertFalse(out.contains("abc123"));
        assertFalse(out.contains("xyz123"));
        assertFalse(out.contains("sk-abcdefghijklmn"));
        assertTrue(out.contains("[已脱敏]"));
    }

    @Test
    void masksBearerToken() {
        String out = sanitizer.sanitize("Authorization: Bearer ABCDEFG.12345");
        assertFalse(out.contains("ABCDEFG.12345"));
        assertTrue(out.contains("Bearer"));
    }

    @Test
    void sanitizesJsonRecursively() throws Exception {
        JsonNode node = objectMapper.readTree(
                "{\"sql\":\"select * from t where phone='13800138000'\",\"email\":\"a@b.com\",\"n\":1}");
        JsonNode out = sanitizer.sanitize(node);
        String text = out.toString();
        assertFalse(text.contains("13800138000"));
        assertFalse(text.contains("a@b.com"));
        assertEquals(1, out.path("n").asInt());
    }

    @Test
    void leavesNormalTextUnchanged() {
        String text = "关键词：金额、支付、pay_value";
        assertEquals(text, sanitizer.sanitize(text));
    }
}

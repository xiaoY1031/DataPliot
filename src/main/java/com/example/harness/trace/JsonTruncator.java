package com.example.harness.trace;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 在保持合法 JSON 的前提下，对超预算的 JSON 节点或纯文本做递归截断。
 * 数组丢弃尾部元素，对象丢弃放不下的字段，文本在安全边界追加标记。
 */
final class JsonTruncator {

    private static final String TRUNCATION_MARKER = "…[已截断]";

    private final ObjectMapper objectMapper;

    JsonTruncator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    int sizeBytes(JsonNode node) {
        if (node == null) {
            return 0;
        }
        try {
            return objectMapper.writeValueAsBytes(node).length;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("无法计算 JSON 大小", e);
        }
    }

    /** 递归截断 JSON 节点，保证返回的是合法 JSON 且体积不超过 maxBytes（尽力而为）。 */
    JsonNode truncate(JsonNode node, int maxBytes) {
        if (node == null || sizeBytes(node) <= maxBytes) {
            return node;
        }
        return truncateNode(node, maxBytes);
    }

    /** 截断纯文本，超长时在安全边界追加标记。 */
    String truncateText(String text, int maxBytes) {
        if (text == null || utf8Bytes(text) <= maxBytes) {
            return text;
        }
        int maxChars = Math.max(1, maxBytes / 3 - TRUNCATION_MARKER.length());
        return safeSubstring(text, maxChars) + TRUNCATION_MARKER;
    }

    private JsonNode truncateNode(JsonNode node, int budget) {
        if (node.isTextual()) {
            return TextNode.valueOf(truncateText(node.textValue(), budget));
        }
        if (node.isArray()) {
            ArrayNode out = objectMapper.createArrayNode();
            int used = 0;
            for (JsonNode child : node) {
                int childSize = sizeBytes(child);
                if (used + childSize > budget) {
                    break;
                }
                out.add(child);
                used += childSize;
            }
            return out;
        }
        if (node.isObject()) {
            ObjectNode out = objectMapper.createObjectNode();
            int used = 0;
            var fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                int remaining = budget - used;
                if (remaining <= 0) {
                    break;
                }
                JsonNode value = entry.getValue();
                if (sizeBytes(value) > remaining) {
                    value = truncateNode(value, remaining);
                }
                out.set(entry.getKey(), value);
                used += sizeBytes(value);
            }
            return out;
        }
        return node;
    }

    private String safeSubstring(String text, int maxChars) {
        int end = Math.min(text.length(), maxChars);
        if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, Math.max(0, end));
    }

    static int utf8Bytes(String text) {
        return text == null ? 0 : text.getBytes(StandardCharsets.UTF_8).length;
    }
}

package com.example.harness.trace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * 对结构化 Trace 中的字符串值做统一的敏感信息脱敏，避免把密钥、联系方式等复制进 Trace。
 * 只处理值，不改变 JSON 结构；非文本值（数字、布尔、null）原样保留。
 */
final class TraceSanitizer {

    private static final String MASK = "[已脱敏]";

    private static final Pattern[] VALUE_PATTERNS = {
            // 键=值 / 键: 值（保留键名，掩码值）
            Pattern.compile("(?i)(\\b(?:api[_-]?key|apikey|access[_-]?key|private[_-]?key|secret|token|password|passwd|pwd)\\b\\s*[:=]\\s*)(?:[\"'][^\"']*[\"']|[^\\s,;]+)"),
            // Bearer token
            Pattern.compile("(?i)(Bearer\\s+)[A-Za-z0-9._~+/=-]+"),
            // sk- 开头的密钥
            Pattern.compile("\\bsk-[A-Za-z0-9_-]{8,}\\b"),
            // 邮箱
            Pattern.compile("\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b"),
            // 中国大陆手机号
            Pattern.compile("\\b1[3-9]\\d{9}\\b"),
            // 中国大陆身份证号
            Pattern.compile("\\b\\d{17}[\\dXx]\\b")
    };

    String sanitize(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = text;
        for (Pattern pattern : VALUE_PATTERNS) {
            result = pattern.matcher(result).replaceAll(match ->
                    match.groupCount() >= 1 && match.group(1) != null
                            ? match.group(1) + MASK
                            : MASK);
        }
        return result;
    }

    JsonNode sanitize(JsonNode node) {
        if (node == null) {
            return null;
        }
        if (node.isTextual()) {
            return TextNode.valueOf(sanitize(node.textValue()));
        }
        if (node.isArray()) {
            ArrayNode array = JsonNodeFactory.instance.arrayNode();
            node.forEach(child -> array.add(sanitize(child)));
            return array;
        }
        if (node.isObject()) {
            ObjectNode object = JsonNodeFactory.instance.objectNode();
            var fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                object.set(entry.getKey(), sanitize(entry.getValue()));
            }
            return object;
        }
        return node;
    }
}

package com.example.harness.trace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 轻量级结构化工具调用轨迹记录器：纯观测，任何失败都不影响 Agent 执行。
 * 通过 MDC 复用现有 taskId/turnId/llmCallNo 上下文，不新建关联机制。
 */
@Component
public class ToolTraceRecorder {

    private static final Logger log = LoggerFactory.getLogger(ToolTraceRecorder.class);

    static final int MAX_ARGUMENTS_BYTES = 16 * 1024;
    static final int MAX_RESULT_BYTES = 64 * 1024;
    static final int MAX_RECORDS_PER_TASK = 500;
    static final int MAX_TASKS = 10_000;
    static final long MAX_TOTAL_BYTES = 64L * 1024 * 1024;

    private final ObjectMapper objectMapper;
    private final TraceSanitizer sanitizer = new TraceSanitizer();
    private final JsonTruncator truncator;

    private final ConcurrentMap<String, TraceAccumulator> traces = new ConcurrentHashMap<>();
    private final AtomicLong totalBytes = new AtomicLong();

    public ToolTraceRecorder(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.truncator = new JsonTruncator(objectMapper);
    }

    /** 记录一次工具调用；通过 MDC 关联 taskId/turnId/llmCallNo。任何异常都被吞掉。 */
    public void record(
            String toolName,
            String toolCallId,
            String rawArguments,
            boolean success,
            String errorCode,
            String resultContent,
            long durationMs) {
        try {
            doRecord(toolName, toolCallId, rawArguments, success, errorCode, resultContent, durationMs);
        } catch (Throwable t) {
            log.warn("工具轨迹记录失败，已忽略 tool={} error={}", toolName, t.toString());
        }
    }

    /** 返回指定 taskId 的轨迹文档；不存在时返回 null（与"空工具调用列表"明确区分）。 */
    public JsonNode traceFor(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return null;
        }
        TraceAccumulator accumulator = traces.get(taskId);
        if (accumulator == null) {
            return null;
        }
        List<JsonNode> records = accumulator.snapshot();
        ObjectNode document = objectMapper.createObjectNode();
        document.put("taskId", taskId);
        document.put("recordCount", records.size());
        var array = document.putArray("records");
        records.forEach(record -> array.add(record));
        return document;
    }

    private void doRecord(
            String toolName,
            String toolCallId,
            String rawArguments,
            boolean success,
            String errorCode,
            String resultContent,
            long durationMs) {
        String taskId = MDC.get("taskId");
        if (taskId == null || taskId.isBlank()) {
            log.warn("缺少 taskId，跳过工具轨迹记录 tool={}", toolName);
            return;
        }
        String turnId = MDC.get("turnId");
        String llmCallNoText = MDC.get("llmCallNo");

        FieldCapture arguments = captureField(rawArguments, MAX_ARGUMENTS_BYTES);
        FieldCapture result = captureResult(success, errorCode, resultContent);

        ObjectNode record = objectMapper.createObjectNode();
        record.put("timestamp", Instant.now().toString());
        record.put("taskId", taskId);
        if (turnId != null && !turnId.isBlank()) {
            record.put("turnId", turnId);
        }
        if (llmCallNoText != null && !llmCallNoText.isBlank()) {
            try {
                record.put("llmCallNo", Integer.parseInt(llmCallNoText));
            } catch (NumberFormatException ignored) {
                // 忽略无法解析的调用序号。
            }
        }
        record.put("toolCallId", toolCallId == null ? "" : toolCallId);
        record.put("toolName", toolName == null ? "" : toolName);
        record.put("status", success ? "success" : "failure");
        if (!success && errorCode != null && !errorCode.isBlank()) {
            record.put("errorCode", errorCode);
        }
        record.put("durationMs", durationMs);
        record.set("arguments", arguments.value());
        record.put("argumentsTruncated", arguments.truncated());
        record.put("argumentsOriginalSizeBytes", arguments.originalSizeBytes());
        record.set("result", result.value());
        record.put("resultTruncated", result.truncated());
        record.put("resultOriginalSizeBytes", result.originalSizeBytes());

        int recordBytes = truncator.sizeBytes(record);
        long newTotal = totalBytes.addAndGet(recordBytes);
        if (newTotal > MAX_TOTAL_BYTES) {
            totalBytes.addAndGet(-recordBytes);
            log.warn("工具轨迹总内存超限，忽略记录 tool={} task={}", toolName, taskId);
            return;
        }
        TraceAccumulator accumulator = traces.computeIfAbsent(taskId, key -> {
            if (traces.size() >= MAX_TASKS) {
                log.warn("工具轨迹任务数已达上限 {}，忽略新任务 {}", MAX_TASKS, key);
                return null;
            }
            return new TraceAccumulator();
        });
        if (accumulator == null) {
            totalBytes.addAndGet(-recordBytes);
            return;
        }
        if (!accumulator.append(record)) {
            totalBytes.addAndGet(-recordBytes);
            log.warn("工具轨迹单任务记录数超限，忽略记录 tool={} task={}", toolName, taskId);
        }
    }

    private FieldCapture captureField(String raw, int maxBytes) {
        String original = raw == null ? "" : raw;
        int originalBytes = JsonTruncator.utf8Bytes(original);
        if (original.isEmpty()) {
            return new FieldCapture(TextNode.valueOf(""), false, 0);
        }
        try {
            JsonNode parsed = objectMapper.readTree(original);
            JsonNode sanitized = sanitizer.sanitize(parsed);
            boolean truncated = truncator.sizeBytes(sanitized) > maxBytes;
            JsonNode value = truncated ? truncator.truncate(sanitized, maxBytes) : sanitized;
            return new FieldCapture(value, truncated, originalBytes);
        } catch (Exception e) {
            String sanitizedText = sanitizer.sanitize(original);
            String truncatedText = truncator.truncateText(sanitizedText, maxBytes);
            boolean truncated = !sanitizedText.equals(truncatedText);
            return new FieldCapture(TextNode.valueOf(truncatedText), truncated, originalBytes);
        }
    }

    private FieldCapture captureResult(boolean success, String errorCode, String content) {
        if (success) {
            return captureField(content, MAX_RESULT_BYTES);
        }
        String original = content == null ? "" : content;
        int originalBytes = JsonTruncator.utf8Bytes(original);
        String message = sanitizer.sanitize(original);
        String truncatedMessage = truncator.truncateText(message, MAX_RESULT_BYTES);
        boolean truncated = !message.equals(truncatedMessage);
        ObjectNode node = objectMapper.createObjectNode();
        node.put("errorCode", errorCode == null ? "" : errorCode);
        node.put("message", truncatedMessage);
        return new FieldCapture(node, truncated, originalBytes);
    }

    private record FieldCapture(JsonNode value, boolean truncated, int originalSizeBytes) {
    }

    private static final class TraceAccumulator {
        private final List<JsonNode> records = new ArrayList<>();

        synchronized boolean append(JsonNode record) {
            if (records.size() >= MAX_RECORDS_PER_TASK) {
                return false;
            }
            if (record.isObject()) {
                ((ObjectNode) record).put("seq", records.size() + 1);
            }
            records.add(record);
            return true;
        }

        synchronized List<JsonNode> snapshot() {
            return List.copyOf(records);
        }
    }
}

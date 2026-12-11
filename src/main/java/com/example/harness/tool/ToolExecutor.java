package com.example.harness.tool;

import com.example.harness.security.AuthorizationDecision;
import com.example.harness.security.OperationKind;
import com.example.harness.security.PolicyEngine;
import com.example.harness.security.PolicySnapshot;
import com.example.harness.security.SecurityAccessException;
import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityAuditLogger;
import com.example.harness.security.SecurityAuditOutcome;
import com.example.harness.security.SecurityAuditStage;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityErrorCode;
import com.example.harness.security.ToolAuthorizer;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.harness.trace.ToolTraceRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

@Component
public class ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolExecutor.class);

    private final ToolRegistry toolRegistry;
    private final ObjectMapper objectMapper;
    private final ToolTraceRecorder traceRecorder;
    private final PolicyEngine policyEngine;
    private final ToolAuthorizer toolAuthorizer;
    private final SecurityAuditLogger securityAuditLogger;

    public ToolExecutor(
            ToolRegistry toolRegistry,
            ObjectMapper objectMapper,
            ToolTraceRecorder traceRecorder,
            PolicyEngine policyEngine,
            ToolAuthorizer toolAuthorizer,
            SecurityAuditLogger securityAuditLogger) {
        this.toolRegistry = toolRegistry;
        this.objectMapper = objectMapper;
        this.traceRecorder = traceRecorder;
        this.policyEngine = policyEngine;
        this.toolAuthorizer = toolAuthorizer;
        this.securityAuditLogger = securityAuditLogger;
    }

    /** 缺少可信安全上下文的旧入口始终失败关闭。 */
    public String execute(String toolName) {
        return execute(null, toolName, "{}").toModelContent();
    }

    /** 缺少可信安全上下文的旧入口始终失败关闭。 */
    public ToolResult execute(String toolCallId, String toolName, String rawArguments) {
        return execute(null, toolCallId, toolName, rawArguments);
    }

    /** 授权通过后才解析模型参数并执行工具。 */
    public ToolResult execute(
            SecurityContext securityContext,
            String toolCallId,
            String toolName,
            String rawArguments) {
        SecurityContext invocationContext = bindToolCallId(securityContext, toolCallId);
        return executeLogged(toolCallId, toolName, rawArguments,
                () -> authorizeAndExecute(
                        invocationContext, toolCallId, toolName, rawArguments));
    }

    private ToolResult authorizeAndExecute(
            SecurityContext context,
            String toolCallId,
            String toolName,
            String rawArguments) {
        OperationKind operation = OperationKind.TOOL_EXECUTE;
        if (context == null || context.principal() == null) {
            return denied(
                    context, toolCallId, toolName, operation, null,
                    SecurityErrorCode.CONTEXT_REQUIRED);
        }
        if (!context.toolName().equals(toolName)) {
            return denied(
                    context, toolCallId, toolName, operation, null,
                    SecurityErrorCode.CONTEXT_MISMATCH);
        }

        PolicySnapshot snapshot;
        try {
            snapshot = policyEngine.acquireSnapshot();
        } catch (SecurityAccessException e) {
            return denied(context, toolCallId, toolName, operation, null, e.error());
        } catch (RuntimeException e) {
            return denied(
                    context, toolCallId, toolName, operation, null,
                    SecurityErrorCode.POLICY_UNAVAILABLE);
        }
        if (snapshot == null) {
            return denied(
                    context, toolCallId, toolName, operation, null,
                    SecurityErrorCode.POLICY_UNAVAILABLE);
        }

        AuthorizationDecision toolDecision;
        try {
            toolDecision = toolAuthorizer.authorize(context, operation, snapshot);
        } catch (SecurityAccessException e) {
            return denied(context, toolCallId, toolName, operation, snapshot, e.error());
        } catch (RuntimeException e) {
            return denied(
                    context, toolCallId, toolName, operation, snapshot,
                    SecurityErrorCode.AUTHORIZATION_FAILED);
        }
        if (toolDecision == null) {
            return denied(
                    context, toolCallId, toolName, operation, snapshot,
                    SecurityErrorCode.AUTHORIZATION_FAILED);
        }
        if (!toolDecision.allowed()) {
            return denied(
                    context, toolCallId, toolName, operation, snapshot,
                    toolDecision.denialReason());
        }
        AuthorizationDecision resourceDecision;
        try {
            resourceDecision = policyEngine.authorizeDataSource(context, snapshot);
        } catch (SecurityAccessException e) {
            return denied(context, toolCallId, toolName, operation, snapshot, e.error());
        } catch (RuntimeException e) {
            return denied(
                    context, toolCallId, toolName, operation, snapshot,
                    SecurityErrorCode.AUTHORIZATION_FAILED);
        }
        if (resourceDecision == null) {
            return denied(
                    context, toolCallId, toolName, operation, snapshot,
                    SecurityErrorCode.AUTHORIZATION_FAILED);
        }
        if (!resourceDecision.allowed()) {
            return denied(
                    context, toolCallId, toolName, operation, snapshot,
                    resourceDecision.denialReason());
        }
        if (toolRegistry.find(toolName).isEmpty()) {
            return denied(
                    context, toolCallId, toolName, operation, snapshot,
                    SecurityErrorCode.TOOL_UNKNOWN);
        }

        if (!recordAudit(auditEvent(
                context, toolCallId, toolName, operation, snapshot, true, null))) {
            return ToolResult.failure(
                    SecurityErrorCode.AUDIT_UNAVAILABLE.code(),
                    SecurityErrorCode.AUDIT_UNAVAILABLE.publicMessage());
        }
        ToolResult businessResult = executeRaw(context, toolCallId, toolName, rawArguments);
        if (recordAudit(completionAuditEvent(
                context, toolName, operation, snapshot, businessResult))) {
            return businessResult;
        }
        log.error(
                "工具完成审计不可用 tool={} taskId={} toolCallId={} requestId={} "
                        + "businessSuccess={} businessErrorCode={} automaticRetryProhibited=true",
                toolName, context.taskId(), context.toolCallId(), context.requestId(),
                businessResult.success(), businessResult.errorCode());
        return auditCompletionUnavailable();
    }

    private ToolResult executeRaw(
            SecurityContext context,
            String toolCallId,
            String toolName,
            String rawArguments) {
        AgentTool tool = toolRegistry.find(toolName).orElse(null);
        if (tool == null) {
            return ToolResult.failure("UNKNOWN_TOOL", "不支持的工具：" + toolName);
        }

        JsonNode arguments;
        try {
            arguments = objectMapper.readTree(rawArguments);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            return ToolResult.failure("INVALID_ARGUMENTS", "参数不是有效 JSON");
        }

        return execute(context, tool, new ToolInvocation(toolCallId, toolName, arguments));
    }

    public ToolResult execute(ToolInvocation invocation) {
        return execute((SecurityContext) null, invocation);
    }

    public ToolResult execute(SecurityContext securityContext, ToolInvocation invocation) {
        String callId = invocation == null ? null : invocation.toolCallId();
        String toolName = invocation == null ? null : invocation.name();
        String rawArguments = invocation == null || invocation.arguments() == null
                ? "{}"
                : serializeArguments(invocation.arguments());
        SecurityContext invocationContext = bindToolCallId(securityContext, callId);
        return executeLogged(callId, toolName, rawArguments,
                () -> authorizeAndExecute(
                        invocationContext, callId, toolName, rawArguments));
    }

    private SecurityContext bindToolCallId(SecurityContext context, String toolCallId) {
        return context == null ? null : context.withToolCallId(toolCallId);
    }

    private ToolResult denied(
            SecurityContext context,
            String requestedToolCallId,
            String requestedToolName,
            OperationKind operation,
            PolicySnapshot snapshot,
            SecurityErrorCode error) {
        recordAudit(auditEvent(
                context, requestedToolCallId, requestedToolName,
                operation, snapshot, false, error));
        return ToolResult.failure(error.code(), error.publicMessage());
    }

    private boolean recordAudit(SecurityAuditEvent event) {
        try {
            securityAuditLogger.record(event);
            return true;
        } catch (RuntimeException e) {
            log.error(
                    "安全审计写入失败 outcome={} errorCode={} tool={} toolCallId={} "
                            + "requestId={} exceptionType={}",
                    event.outcome(), event.errorCode(), event.toolName(), event.toolCallId(),
                    event.requestId(), e.getClass().getSimpleName());
            return false;
        }
    }

    private SecurityAuditEvent auditEvent(
            SecurityContext context,
            String requestedToolCallId,
            String requestedToolName,
            OperationKind operation,
            PolicySnapshot snapshot,
            boolean authorized,
            SecurityErrorCode error) {
        return new SecurityAuditEvent(
                context == null ? null : context.principal().id(),
                requestedToolName,
                context == null ? null : context.dataSourceId(),
                context == null ? null : context.taskId(),
                context == null ? requestedToolCallId : context.toolCallId(),
                context == null ? null : context.requestId(),
                SecurityAuditStage.TOOL_ENTRY,
                operation,
                snapshot == null ? null : snapshot.version().value(),
                snapshot == null ? null : snapshot.snapshotId().value(),
                authorized,
                Instant.now(),
                error == null ? null : error.code(),
                authorized ? SecurityAuditOutcome.ALLOWED : SecurityAuditOutcome.DENIED);
    }

    private SecurityAuditEvent completionAuditEvent(
            SecurityContext context,
            String toolName,
            OperationKind operation,
            PolicySnapshot snapshot,
            ToolResult result) {
        return new SecurityAuditEvent(
                context.principal().id(),
                toolName,
                context.dataSourceId(),
                context.taskId(),
                context.toolCallId(),
                context.requestId(),
                SecurityAuditStage.TOOL_COMPLETION,
                operation,
                snapshot.version().value(),
                snapshot.snapshotId().value(),
                true,
                Instant.now(),
                result.success() ? null : result.errorCode(),
                result.success()
                        ? SecurityAuditOutcome.ALLOWED
                        : SecurityAuditOutcome.EXECUTION_FAILED);
    }

    private ToolResult auditCompletionUnavailable() {
        return ToolResult.failure(
                SecurityErrorCode.AUDIT_COMPLETION_UNAVAILABLE.code(),
                SecurityErrorCode.AUDIT_COMPLETION_UNAVAILABLE.publicMessage());
    }

    private ToolResult executeLogged(
            String toolCallId,
            String toolName,
            String rawArguments,
            Supplier<ToolResult> action) {
        long startedAt = System.nanoTime();
        log.info("工具开始执行 tool={} toolCallId={}", toolName, toolCallId);
        try {
            ToolResult result = action.get();
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
            if (result.success()) {
                log.info("工具执行成功 tool={} toolCallId={} elapsedMs={} resultLength={}",
                        toolName, toolCallId, elapsedMs, result.content().length());
                logResultMetadata(toolName, toolCallId, result.content());
            } else if ("SQL_SAFETY_REJECTED".equals(result.errorCode())) {
                log.warn("工具执行失败 tool={} toolCallId={} elapsedMs={} errorCode={} reason={}",
                        toolName, toolCallId, elapsedMs, result.errorCode(), safeLogDetail(result.content()));
            } else {
                log.warn("工具执行失败 tool={} toolCallId={} elapsedMs={} errorCode={}",
                        toolName, toolCallId, elapsedMs, result.errorCode());
            }
            if (traceRecorder != null) {
                traceRecorder.record(toolName, toolCallId, rawArguments,
                        result.success(), result.errorCode(), result.content(), elapsedMs);
            }
            return result;
        } catch (RuntimeException e) {
            long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000;
            log.error("工具执行异常 tool={} toolCallId={} elapsedMs={} exceptionType={}",
                    toolName, toolCallId, elapsedMs, e.getClass().getSimpleName());
            if (traceRecorder != null) {
                traceRecorder.record(toolName, toolCallId, rawArguments,
                        false, "EXECUTION_EXCEPTION", exceptionMessage(e), elapsedMs);
            }
            throw e;
        }
    }

    private String serializeArguments(JsonNode arguments) {
        try {
            return objectMapper.writeValueAsString(arguments);
        } catch (JsonProcessingException e) {
            return arguments.toString();
        }
    }

    private String exceptionMessage(Throwable t) {
        String message = t.getMessage();
        return message == null || message.isBlank() ? t.getClass().getSimpleName() : message;
    }

    private void logResultMetadata(String toolName, String toolCallId, String content) {
        try {
            JsonNode node = objectMapper.readTree(content);
            if (node != null && node.isObject() && node.has("truncated")) {
                log.info("工具结果元数据 tool={} toolCallId={} truncated={} truncationReasons={}",
                        toolName,
                        toolCallId,
                        node.path("truncated").asBoolean(false),
                        node.path("truncationReasons"));
            }
        } catch (JsonProcessingException | IllegalArgumentException ignored) {
            // 非 JSON 工具结果不需要额外元数据日志。
        }
    }

    private String safeLogDetail(String content) {
        String compact = content == null ? "" : content
                .replaceAll("'(?:''|[^'])*'", "'?'")
                .replaceAll("\"(?:\\\\.|[^\"\\\\])*\"", "\"?\"")
                .replaceAll("[\\r\\n\\t]+", " ")
                .trim();
        return compact.length() <= 300 ? compact : compact.substring(0, 300) + "...";
    }

    private ToolResult execute(
            SecurityContext context,
            AgentTool tool,
            ToolInvocation invocation) {
        String validationError = validateArguments(tool.definition(), invocation.arguments());
        if (validationError != null) {
            return ToolResult.failure("INVALID_ARGUMENTS", validationError);
        }

        try {
            ToolResult result = tool.execute(context, invocation);
            return result == null
                    ? ToolResult.failure("EXECUTION_ERROR", "工具没有返回执行结果")
                    : result;
        } catch (RuntimeException e) {
            log.error("工具执行异常已转换 tool={} toolCallId={} exceptionType={}",
                    invocation.name(), invocation.toolCallId(),
                    e.getClass().getSimpleName());
            return ToolResult.failure("EXECUTION_ERROR", "工具执行失败");
        }
    }

    /** 对当前本地工具支持的对象参数 Schema 进行基础校验。 */
    private String validateArguments(ToolDefinition definition, JsonNode arguments) {
        if (arguments == null || !arguments.isObject()) {
            return definition.name() + " 的参数必须是 JSON 对象";
        }

        Map<String, Object> schema = definition.parameters();
        Object requiredValue = schema.get("required");
        if (requiredValue instanceof List<?> required) {
            for (Object name : required) {
                if (name instanceof String requiredName && !arguments.has(requiredName)) {
                    return "缺少必填参数：" + requiredName;
                }
            }
        }

        Map<?, ?> properties = schema.get("properties") instanceof Map<?, ?> value
                ? value
                : Map.of();
        if (Boolean.FALSE.equals(schema.get("additionalProperties"))) {
            var fieldNames = arguments.fieldNames();
            while (fieldNames.hasNext()) {
                String fieldName = fieldNames.next();
                if (!properties.containsKey(fieldName)) {
                    return "不支持的参数：" + fieldName;
                }
            }
        }

        var fields = arguments.properties().iterator();
        while (fields.hasNext()) {
            var field = fields.next();
            Object propertySchema = properties.get(field.getKey());
            if (propertySchema instanceof Map<?, ?> propertyMap
                    && propertyMap.get("type") instanceof String expectedType
                    && !matchesType(field.getValue(), expectedType)) {
                return "参数 " + field.getKey() + " 的类型必须是 " + expectedType;
            }
        }
        return null;
    }

    private boolean matchesType(JsonNode value, String expectedType) {
        return switch (expectedType) {
            case "string" -> value.isTextual();
            case "integer" -> value.isIntegralNumber();
            case "number" -> value.isNumber();
            case "boolean" -> value.isBoolean();
            case "array" -> value.isArray();
            case "object" -> value.isObject();
            default -> true;
        };
    }
}

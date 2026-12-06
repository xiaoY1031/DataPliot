package com.example.harness.tool;

import com.example.harness.security.SecurityContext;
import com.example.harness.security.gateway.GatewayResult;
import com.example.harness.security.gateway.MetadataRequest;
import com.example.harness.security.gateway.MetadataResult;
import com.example.harness.security.gateway.SecurityGateway;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 将 Schema 搜索请求适配到统一 SecurityGateway。 */
@Component
public class SearchSchemaTool implements AgentTool {

    static final int MAX_KEYWORDS = 20;
    static final int MAX_KEYWORD_LENGTH = 64;

    private static final ToolDefinition DEFINITION = new ToolDefinition(
            "search_schema",
            "根据业务关键词搜索当前数据库普通表的表名、表注释、字段名和字段注释，"
                    + "返回带匹配原因的候选表；适合目标明确但尚不知道准确表名时使用",
            Map.of(
                    "type", "object",
                    "properties", Map.of(
                            "keywords", Map.of(
                                    "type", "array",
                                    "description", "1 到 20 个业务关键词；可同时提供中文、英文翻译和少量常见同义词",
                                    "minItems", 1,
                                    "maxItems", MAX_KEYWORDS,
                                    "items", Map.of(
                                            "type", "string",
                                            "maxLength", MAX_KEYWORD_LENGTH))),
                    "required", List.of("keywords"),
                    "additionalProperties", false));

    private final SecurityGateway securityGateway;

    public SearchSchemaTool(SecurityGateway securityGateway) {
        this.securityGateway = securityGateway;
    }

    @Override
    public ToolDefinition definition() {
        return DEFINITION;
    }

    @Override
    public ToolResult execute(ToolInvocation invocation) {
        return ToolResult.failure("SECURITY_CONTEXT_REQUIRED", "安全上下文不可用");
    }

    @Override
    public ToolResult execute(SecurityContext context, ToolInvocation invocation) {
        var node = invocation.arguments().path("keywords");
        List<String> keywords = new ArrayList<>();
        if (node.isArray()) {
            node.forEach(item -> keywords.add(item.isTextual() ? item.asText() : null));
        }
        GatewayResult<MetadataResult> result = securityGateway.readMetadata(
                context, MetadataRequest.searchSchema(keywords));
        return result.success()
                ? ToolResult.success(result.value().json())
                : ToolResult.failure(result.errorCode(), result.message());
    }
}

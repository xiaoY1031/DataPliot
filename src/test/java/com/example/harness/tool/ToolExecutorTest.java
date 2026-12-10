package com.example.harness.tool;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.example.harness.security.SecurityTestSupport.execute;

@SpringBootTest(properties = {
        "llm.api-key=test-key",
        "llm.base-url=https://example.test/v1",
        "llm.model=test-model"
})
class ToolExecutorTest {

    @Autowired
    private ToolExecutor toolExecutor;

    @Autowired
    private ToolRegistry toolRegistry;

    /** 验证 Spring 注入的执行器能调用本地工具；不发送真实模型 API 请求。 */
    @Test
    void shouldExecuteLoadSkillTool() {
        String result = execute(
                toolExecutor, null, "load_skill", "{\"name\":\"data-analysis\"}")
                .toModelContent();

        assertTrue(result.contains("Data Analysis"));
        assertTrue(toolRegistry.find("load_skill").isPresent());
        assertFalse(toolRegistry.find("get_project_info").isPresent());
        assertFalse(toolRegistry.find("list_files").isPresent());
    }

    @Test
    void returnsStructuredErrorForUnknownTool() {
        ToolResult result = execute(toolExecutor, "call_1", "missing_tool", "{}");

        assertFalse(result.success());
        assertEquals("SECURITY_TOOL_UNKNOWN", result.errorCode());
    }

    @Test
    void rejectsMalformedAndUnexpectedArguments() {
        ToolResult malformed = execute(toolExecutor, "call_1", "load_skill", "not-json");
        ToolResult unexpected = execute(
                toolExecutor,
                "call_2", "load_skill",
                "{\"name\":\"data-analysis\",\"unexpected\":true}");

        assertEquals("INVALID_ARGUMENTS", malformed.errorCode());
        assertEquals("INVALID_ARGUMENTS", unexpected.errorCode());
        assertTrue(unexpected.content().contains("unexpected"));
    }
}

package com.example.harness.llm;

import com.example.harness.llm.model.LlmMessage;
import com.example.harness.llm.model.LlmRequest;
import com.example.harness.llm.model.LlmToolCall;
import com.example.harness.tool.ToolDefinition;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.HttpServerErrorException;

import java.net.SocketTimeoutException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class OpenAiCompatibleLlmClientTest {

    @Test
    void sendsStructuredRequestAndParsesAnswerAndUsage() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        OpenAiCompatibleLlmClient client = createClient(builder);

        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andExpect(header("Authorization", "Bearer test-key"))
                .andExpect(jsonPath("$.model").value("configured-model"))
                .andExpect(jsonPath("$.messages[0].role").value("system"))
                .andExpect(jsonPath("$.messages[0].content").value("系统提示"))
                .andExpect(jsonPath("$.messages[1].role").value("user"))
                .andExpect(jsonPath("$.messages[1].content").value("你好"))
                .andExpect(jsonPath("$.tools[0].function.name").value("list_tables"))
                .andExpect(jsonPath("$.tool_choice").value("auto"))
                .andRespond(withSuccess("""
                        {"model":"deepseek-chat","usage":{
                        "prompt_tokens":10,"completion_tokens":4,"total_tokens":14},
                        "choices":[{"finish_reason":"stop",
                        "message":{"role":"assistant","content":"你好"}}]}
                        """, MediaType.APPLICATION_JSON));

        var response = client.complete(new LlmRequest(
                List.of(LlmMessage.system("系统提示"), LlmMessage.user("你好")),
                List.of(toolDefinition("list_tables", Map.of(
                        "type", "object",
                        "properties", Map.of(),
                        "required", List.of(),
                        "additionalProperties", false)))));

        assertEquals("你好", response.assistantMessage().content());
        assertEquals("stop", response.finishReason());
        assertEquals("deepseek-chat", response.model());
        assertEquals(10, response.usage().promptTokens());
        assertEquals(4, response.usage().completionTokens());
        assertEquals(14, response.usage().totalTokens());
        assertEquals(List.of(), response.assistantMessage().toolCalls());
        server.verify();
    }

    @Test
    void parsesToolCallsAndPreservesAssistantHistory() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        OpenAiCompatibleLlmClient client = createClient(builder);

        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andExpect(jsonPath("$.messages[1].role").value("assistant"))
                .andExpect(jsonPath("$.messages[1].tool_calls[0].id").value("call_1"))
                .andExpect(jsonPath("$.messages[1].tool_calls[0].function.arguments")
                        .value("{\"table_name\":\"orders\"}"))
                .andExpect(jsonPath("$.messages[2].role").value("tool"))
                .andExpect(jsonPath("$.messages[2].tool_call_id").value("call_1"))
                .andRespond(withSuccess("""
                        {"choices":[{"finish_reason":"tool_calls","message":{
                        "role":"assistant","content":null,"tool_calls":[{
                        "id":"call_2","type":"function","function":{
                        "name":"describe_table","arguments":"{\\\"table_name\\\":\\\"orders\\\"}"}}]}}]}
                        """, MediaType.APPLICATION_JSON));

        var previousCall = new LlmToolCall(
                "call_1", "function", "describe_table", "{\"table_name\":\"orders\"}");
        var response = client.complete(new LlmRequest(
                List.of(
                        LlmMessage.user("查看目录"),
                        LlmMessage.assistant(null, List.of(previousCall)),
                        LlmMessage.tool("call_1", "[目录] main")),
                List.of()));

        assertNull(response.assistantMessage().content());
        assertEquals("tool_calls", response.finishReason());
        assertEquals("configured-model", response.model());
        assertFalse(response.usage().known());
        assertEquals("call_2", response.assistantMessage().toolCalls().get(0).id());
        assertEquals("describe_table", response.assistantMessage().toolCalls().get(0).name());
        assertEquals("{\"table_name\":\"orders\"}",
                response.assistantMessage().toolCalls().get(0).arguments());
        server.verify();
    }

    @Test
    void sendsParameterSchemaProvidedByRegistryTool() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        OpenAiCompatibleLlmClient client = createClient(builder);

        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andExpect(jsonPath("$.tools.length()").value(1))
                .andExpect(jsonPath("$.tools[0].function.name").value("describe_table"))
                .andExpect(jsonPath("$.tools[0].function.parameters.properties.table_name.type")
                        .value("string"))
                .andExpect(jsonPath("$.tools[0].function.parameters.required[0]")
                        .value("table_name"))
                .andExpect(jsonPath("$.tools[0].function.parameters.additionalProperties")
                        .value(false))
                .andRespond(withSuccess("""
                        {"choices":[{"message":{"role":"assistant","content":"ok"}}]}
                        """, MediaType.APPLICATION_JSON));

        client.complete(new LlmRequest(
                List.of(LlmMessage.user("查看表结构")),
                List.of(toolDefinition("describe_table", Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "table_name", Map.of("type", "string")),
                        "required", List.of("table_name"),
                        "additionalProperties", false)))));
        server.verify();
    }

    @Test
    void omitsToolFieldsWhenNoToolsAreAvailable() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        OpenAiCompatibleLlmClient client = createClient(builder);

        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andExpect(jsonPath("$.tools").doesNotExist())
                .andExpect(jsonPath("$.tool_choice").doesNotExist())
                .andRespond(withSuccess("""
                        {"choices":[{"finish_reason":"stop",
                        "message":{"role":"assistant","content":"最终答案"}}]}
                        """, MediaType.APPLICATION_JSON));

        var response = client.complete(new LlmRequest(
                List.of(LlmMessage.user("直接回答")),
                List.of()));

        assertEquals("最终答案", response.assistantMessage().content());
        server.verify();
    }

    @Test
    void rejectsInvalidCompatibleResponse() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        OpenAiCompatibleLlmClient client = createClient(builder);

        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andRespond(withSuccess("{\"choices\":[]}", MediaType.APPLICATION_JSON));

        var error = assertThrows(IllegalStateException.class,
                () -> client.complete(new LlmRequest(List.of(), List.of())));
        assertEquals("模型 API 没有返回有效回答", error.getMessage());
        server.verify();
    }

    @Test
    void rejectsToolCallWithoutId() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        OpenAiCompatibleLlmClient client = createClient(builder);

        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andRespond(withSuccess("""
                        {"choices":[{"message":{"role":"assistant","content":null,
                        "tool_calls":[{"type":"function","function":{
                        "name":"list_tables","arguments":"{}"}}]}}]}
                        """, MediaType.APPLICATION_JSON));

        var error = assertThrows(IllegalStateException.class,
                () -> client.complete(new LlmRequest(List.of(), List.of())));
        assertEquals("模型 API 返回的工具调用缺少 ID", error.getMessage());
        server.verify();
    }

    @Test
    void preservesMissingArgumentsForExecutorValidation() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        OpenAiCompatibleLlmClient client = createClient(builder);

        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andRespond(withSuccess("""
                        {"choices":[{"message":{"role":"assistant","content":null,
                        "tool_calls":[{"id":"call_1","type":"function","function":{
                        "name":"list_tables"}}]}}]}
                        """, MediaType.APPLICATION_JSON));

        var response = client.complete(new LlmRequest(List.of(), List.of()));

        assertEquals("", response.assistantMessage().toolCalls().get(0).arguments());
        server.verify();
    }

    @Test
    void rejectsMissingApiKeyWithGenericMessage() {
        OpenAiCompatibleLlmClient client = new OpenAiCompatibleLlmClient(
                "", "https://example.test/v1", "configured-model", RestClient.builder());

        var error = assertThrows(IllegalStateException.class,
                () -> client.complete(new LlmRequest(List.of(), List.of())));

        assertEquals("请配置 LLM_API_KEY", error.getMessage());
    }

    @Test
    void propagatesTransportTimeoutWithoutRetrying() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        OpenAiCompatibleLlmClient client = createClient(builder);

        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andRespond(withException(new SocketTimeoutException("read timed out")));

        assertThrows(ResourceAccessException.class,
                () -> client.complete(new LlmRequest(List.of(), List.of())));
        server.verify();
    }

    @Test
    void propagatesApiFailureWithoutRetrying() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        OpenAiCompatibleLlmClient client = createClient(builder);

        server.expect(requestTo("https://example.test/v1/chat/completions"))
                .andRespond(withStatus(HttpStatus.BAD_GATEWAY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"error\":\"upstream unavailable\"}"));

        assertThrows(HttpServerErrorException.class,
                () -> client.complete(new LlmRequest(List.of(), List.of())));
        server.verify();
    }

    private OpenAiCompatibleLlmClient createClient(RestClient.Builder builder) {
        return new OpenAiCompatibleLlmClient(
                "test-key",
                "https://example.test/v1",
                "configured-model",
                builder);
    }

    private ToolDefinition toolDefinition(String name, Map<String, Object> parameters) {
        return new ToolDefinition(name, "test tool", parameters);
    }
}

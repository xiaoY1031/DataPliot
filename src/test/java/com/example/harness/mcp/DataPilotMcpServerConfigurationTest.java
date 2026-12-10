package com.example.harness.mcp;

import com.example.harness.security.PrincipalResolver;
import com.example.harness.security.SecurityContextFactory;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.tool.AgentTool;
import com.example.harness.tool.ToolDefinition;
import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DataPilotMcpServerConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(JacksonAutoConfiguration.class))
            .withUserConfiguration(DataPilotMcpServerConfiguration.class)
            .withBean(ToolRegistry.class, DataPilotMcpServerConfigurationTest::coreRegistry)
            .withBean(ToolExecutor.class, () -> mock(ToolExecutor.class))
            .withBean(PrincipalResolver.class, () -> SecurityTestSupport::principal)
            .withBean(SecurityContextFactory.class, () -> new SecurityContextFactory("default"));

    @Test
    void defaultConfigurationDoesNotCreateMcpInfrastructure() {
        contextRunner.run(context -> {
            assertThat(context).doesNotHaveBean(DataPilotMcpProperties.class);
            assertThat(context).doesNotHaveBean(McpJsonMapper.class);
            assertThat(context).doesNotHaveBean(DataPilotMcpToolAdapter.class);
            assertThat(context).doesNotHaveBean(HttpServletStatelessServerTransport.class);
            assertThat(context).doesNotHaveBean(McpStatelessSyncServer.class);
            assertThat(context).doesNotHaveBean(ServletRegistrationBean.class);
        });
    }

    @Test
    void enabledConfigurationCreatesStatelessServerAndExactServletMapping() {
        contextRunner
                .withPropertyValues(
                        "datapilot.mcp.enabled=true",
                        "datapilot.mcp.endpoint=/custom-mcp",
                        "datapilot.mcp.server-name=datapilot-test")
                .run(context -> {
                    assertThat(context).hasSingleBean(DataPilotMcpProperties.class);
                    assertThat(context).hasSingleBean(McpJsonMapper.class);
                    assertThat(context).hasSingleBean(DataPilotMcpToolAdapter.class);
                    assertThat(context).hasSingleBean(HttpServletStatelessServerTransport.class);
                    assertThat(context).hasSingleBean(McpStatelessSyncServer.class);
                    assertThat(context).hasSingleBean(ServletRegistrationBean.class);

                    DataPilotMcpProperties properties = context.getBean(DataPilotMcpProperties.class);
                    assertThat(properties.getEndpoint()).isEqualTo("/custom-mcp");
                    assertThat(properties.getServerName()).isEqualTo("datapilot-test");

                    ServletRegistrationBean<?> registration = context.getBean(ServletRegistrationBean.class);
                    assertThat(registration.getServletName()).isEqualTo("dataPilotMcpServlet");
                    assertThat(registration.getUrlMappings()).containsExactly("/custom-mcp");
                    assertThat(registration.isAsyncSupported()).isTrue();

                    McpStatelessSyncServer server = context.getBean(McpStatelessSyncServer.class);
                    assertThat(server.listTools())
                            .extracting(tool -> tool.name())
                            .containsExactly(
                                    "describe_table",
                                    "execute_readonly_sql",
                                    "list_tables",
                                    "load_skill",
                                    "sample_table_data",
                                    "search_schema");
                });
    }

    @Test
    void rejectsRequestWithUntrustedHost() {
        contextRunner
                .withPropertyValues(
                        "datapilot.mcp.enabled=true",
                        "datapilot.mcp.allowed-hosts[0]=mcp.example.test",
                        "datapilot.mcp.allowed-origins[0]=https://agent.example.test")
                .run(context -> {
                    HttpServletStatelessServerTransport transport =
                            context.getBean(HttpServletStatelessServerTransport.class);

                    MockHttpServletResponse response = post(
                            transport,
                            "/mcp",
                            "attacker.example.test",
                            null,
                            "{}");

                    assertThat(response.getStatus()).isEqualTo(421);
                });
    }

    @Test
    void rejectsRequestWithUntrustedOrigin() {
        contextRunner
                .withPropertyValues(
                        "datapilot.mcp.enabled=true",
                        "datapilot.mcp.allowed-hosts[0]=mcp.example.test",
                        "datapilot.mcp.allowed-origins[0]=https://agent.example.test")
                .run(context -> {
                    HttpServletStatelessServerTransport transport =
                            context.getBean(HttpServletStatelessServerTransport.class);

                    MockHttpServletResponse response = post(
                            transport,
                            "/mcp",
                            "mcp.example.test",
                            "https://attacker.example.test",
                            "{}");

                    assertThat(response.getStatus()).isEqualTo(403);
                });
    }

    @Test
    void rejectsRequestLargerThanConfiguredLimit() {
        contextRunner
                .withPropertyValues(
                        "datapilot.mcp.enabled=true",
                        "datapilot.mcp.request-max-bytes=4")
                .run(context -> {
                    HttpServletStatelessServerTransport transport =
                            context.getBean(HttpServletStatelessServerTransport.class);

                    MockHttpServletResponse response = post(
                            transport,
                            "/mcp",
                            "localhost:8080",
                            null,
                            "12345");

                    assertThat(response.getStatus()).isEqualTo(413);
                });
    }

    @Test
    void contextCloseReleasesTransport() {
        AtomicReference<HttpServletStatelessServerTransport> transportReference = new AtomicReference<>();

        contextRunner
                .withPropertyValues("datapilot.mcp.enabled=true")
                .run(context -> transportReference.set(
                        context.getBean(HttpServletStatelessServerTransport.class)));

        MockHttpServletResponse response = post(
                transportReference.get(),
                "/mcp",
                "localhost:8080",
                null,
                "{}");

        assertThat(response.getStatus()).isEqualTo(503);
    }

    @Test
    void transportRejectsRequestsOutsideConfiguredEndpoint() {
        contextRunner
                .withPropertyValues("datapilot.mcp.enabled=true")
                .run(context -> {
                    HttpServletStatelessServerTransport transport =
                            context.getBean(HttpServletStatelessServerTransport.class);

                    MockHttpServletResponse response = post(
                            transport,
                            "/not-mcp",
                            "localhost:8080",
                            null,
                            "{}");

                    assertThat(response.getStatus()).isEqualTo(404);
                });
    }

    private static MockHttpServletResponse post(
            HttpServletStatelessServerTransport transport,
            String requestUri,
            String host,
            String origin,
            String body) {
        try {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", requestUri);
            request.setContentType("application/json");
            request.addHeader("Accept", "application/json, text/event-stream");
            request.addHeader("Host", host);
            if (origin != null) {
                request.addHeader("Origin", origin);
            }
            request.setContent(body.getBytes(StandardCharsets.UTF_8));

            MockHttpServletResponse response = new MockHttpServletResponse();
            transport.service(request, response);
            return response;
        }
        catch (Exception exception) {
            throw new AssertionError("MCP transport request failed", exception);
        }
    }

    private static ToolRegistry coreRegistry() {
        return new ToolRegistry(List.of(
                tool("list_tables", Map.of()),
                tool("describe_table", Map.of("table_name", Map.of("type", "string"))),
                tool("search_schema", Map.of("keywords", Map.of("type", "array"))),
                tool("sample_table_data", Map.of("table_name", Map.of("type", "string"))),
                tool("execute_readonly_sql", Map.of("sql", Map.of("type", "string"))),
                tool("load_skill", Map.of("name", Map.of("type", "string")))));
    }

    private static AgentTool tool(String name, Map<String, Object> properties) {
        AgentTool tool = mock(AgentTool.class);
        when(tool.definition()).thenReturn(new ToolDefinition(
                name,
                "description-" + name,
                Map.of(
                        "type", "object",
                        "properties", properties,
                        "required", List.copyOf(properties.keySet()),
                        "additionalProperties", false)));
        return tool;
    }
}

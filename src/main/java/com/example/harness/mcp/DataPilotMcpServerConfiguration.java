package com.example.harness.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.example.harness.security.PrincipalResolver;
import com.example.harness.security.SecurityContextFactory;
import com.example.harness.tool.ToolExecutor;
import com.example.harness.tool.ToolRegistry;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.server.transport.ServerHttpHeaderValidator;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 在显式启用时注册无会话的 MCP Servlet 基础设施。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(DataPilotMcpProperties.class)
@ConditionalOnProperty(prefix = "datapilot.mcp", name = "enabled", havingValue = "true")
public class DataPilotMcpServerConfiguration {

    private static final String SERVER_VERSION = "0.0.1-SNAPSHOT";

    @Bean
    McpJsonMapper dataPilotMcpJsonMapper(ObjectMapper objectMapper) {
        return new JacksonMcpJsonMapper(objectMapper);
    }

    @Bean
    ServerHttpHeaderValidator dataPilotMcpHttpHeaderValidator(
            DataPilotMcpProperties properties) {
        var builder = DefaultServerTransportSecurityValidator.builder();
        properties.getAllowedHosts().forEach(builder::allowedHost);
        properties.getAllowedOrigins().forEach(builder::allowedOrigin);
        return builder.build();
    }

    @Bean(destroyMethod = "destroy")
    HttpServletStatelessServerTransport dataPilotMcpTransport(
            DataPilotMcpProperties properties,
            McpJsonMapper dataPilotMcpJsonMapper,
            ServerHttpHeaderValidator dataPilotMcpHttpHeaderValidator) {
        return HttpServletStatelessServerTransport.builder()
                .jsonMapper(dataPilotMcpJsonMapper)
                .messageEndpoint(properties.getEndpoint())
                .httpHeaderValidator(dataPilotMcpHttpHeaderValidator)
                .maxRequestSize(properties.getRequestMaxBytes())
                .build();
    }

    @Bean(destroyMethod = "closeGracefully")
    McpStatelessSyncServer dataPilotMcpServer(
            DataPilotMcpProperties properties,
            HttpServletStatelessServerTransport dataPilotMcpTransport,
            McpJsonMapper dataPilotMcpJsonMapper,
            DataPilotMcpToolAdapter dataPilotMcpToolAdapter) {
        return McpServer.sync(dataPilotMcpTransport)
                .serverInfo(properties.getServerName(), SERVER_VERSION)
                .jsonMapper(dataPilotMcpJsonMapper)
                .validateToolInputs(true)
                .tools(dataPilotMcpToolAdapter.toolSpecifications())
                .build();
    }

    @Bean
    DataPilotMcpToolAdapter dataPilotMcpToolAdapter(
            ToolRegistry toolRegistry,
            ToolExecutor toolExecutor,
            PrincipalResolver principalResolver,
            SecurityContextFactory securityContextFactory,
            McpJsonMapper dataPilotMcpJsonMapper) {
        return new DataPilotMcpToolAdapter(
                toolRegistry,
                toolExecutor,
                principalResolver,
                securityContextFactory,
                dataPilotMcpJsonMapper);
    }

    @Bean
    ServletRegistrationBean<HttpServletStatelessServerTransport> dataPilotMcpServletRegistration(
            DataPilotMcpProperties properties,
            HttpServletStatelessServerTransport dataPilotMcpTransport) {
        var registration = new ServletRegistrationBean<>(
                dataPilotMcpTransport, properties.getEndpoint());
        registration.setName("dataPilotMcpServlet");
        registration.setAsyncSupported(true);
        registration.setLoadOnStartup(1);
        return registration;
    }
}

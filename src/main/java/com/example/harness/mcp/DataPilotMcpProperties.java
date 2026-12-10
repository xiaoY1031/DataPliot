package com.example.harness.mcp;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/** DataPilot MCP Servlet transport 的最小配置。 */
@ConfigurationProperties(prefix = "datapilot.mcp")
public class DataPilotMcpProperties {

    private static final List<String> DEFAULT_ALLOWED_HOSTS = List.of(
            "localhost:*",
            "127.0.0.1:*",
            "[::1]:*");

    private static final List<String> DEFAULT_ALLOWED_ORIGINS = List.of(
            "http://localhost:*",
            "http://127.0.0.1:*",
            "http://[::1]:*");

    private boolean enabled;
    private String endpoint = "/mcp";
    private String serverName = "datapilot";
    private int requestMaxBytes = 1024 * 1024;
    private List<String> allowedHosts = DEFAULT_ALLOWED_HOSTS;
    private List<String> allowedOrigins = DEFAULT_ALLOWED_ORIGINS;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        if (endpoint == null || endpoint.isBlank()
                || !endpoint.startsWith("/") || endpoint.contains(" ")) {
            throw new IllegalArgumentException("MCP endpoint 必须是以 / 开头的有效路径");
        }
        this.endpoint = endpoint;
    }

    public String getServerName() {
        return serverName;
    }

    public void setServerName(String serverName) {
        if (serverName == null || serverName.isBlank()) {
            throw new IllegalArgumentException("MCP server-name 不能为空");
        }
        this.serverName = serverName;
    }

    public int getRequestMaxBytes() {
        return requestMaxBytes;
    }

    public void setRequestMaxBytes(int requestMaxBytes) {
        if (requestMaxBytes <= 0) {
            throw new IllegalArgumentException("MCP request-max-bytes 必须大于 0");
        }
        this.requestMaxBytes = requestMaxBytes;
    }

    public List<String> getAllowedHosts() {
        return allowedHosts;
    }

    public void setAllowedHosts(List<String> allowedHosts) {
        this.allowedHosts = validatedPatterns(allowedHosts, "allowed-hosts");
    }

    public List<String> getAllowedOrigins() {
        return allowedOrigins;
    }

    public void setAllowedOrigins(List<String> allowedOrigins) {
        this.allowedOrigins = validatedPatterns(allowedOrigins, "allowed-origins");
    }

    private List<String> validatedPatterns(List<String> patterns, String propertyName) {
        if (patterns == null || patterns.isEmpty()
                || patterns.stream().anyMatch(value -> value == null || value.isBlank())) {
            throw new IllegalArgumentException("MCP " + propertyName + " 不能为空");
        }
        return List.copyOf(patterns);
    }
}

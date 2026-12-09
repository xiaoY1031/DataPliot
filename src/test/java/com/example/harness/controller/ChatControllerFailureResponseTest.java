package com.example.harness.controller;

import com.example.harness.agent.AgentRuntime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "llm.api-key=test-key",
                "llm.base-url=https://example.test/v1",
                "llm.model=test-model"
        })
class ChatControllerFailureResponseTest {

    @LocalServerPort
    private int port;

    @Autowired
    private TestRestTemplate restTemplate;

    @MockBean
    private AgentRuntime agentRuntime;

    @Test
    void genericHttp500DoesNotExposeInternalExceptionOrCredentials() {
        when(agentRuntime.run(any(), any(), anyString())).thenThrow(
                new IllegalStateException(
                        "jdbc:mysql://private-host/db password=super-secret sk-test-secret"));

        ResponseEntity<String> response = restTemplate.postForEntity(
                "http://localhost:" + port + "/api/chat",
                Map.of("message", "触发失败"),
                String.class);

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        String body = response.getBody() == null ? "" : response.getBody();
        assertFalse(body.contains("private-host"));
        assertFalse(body.contains("super-secret"));
        assertFalse(body.contains("sk-test-secret"));
        assertFalse(body.contains("IllegalStateException"));
        assertFalse(body.contains("com.example.harness"));
    }
}

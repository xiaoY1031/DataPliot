package com.example.harness.mcp;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(
        classes = DataPilotMcpDisabledEndpointTest.TestApplication.class,
        properties = "datapilot.mcp.enabled=false")
@AutoConfigureMockMvc
class DataPilotMcpDisabledEndpointTest {

    @Autowired
    private MockMvc mockMvc;

    @Test
    void disabledMcpEndpointIsNotExposed() throws Exception {
        mockMvc.perform(post("/mcp")
                        .contentType("application/json")
                        .content("{}"))
                .andExpect(status().isNotFound());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAutoConfiguration
    @Import(DataPilotMcpServerConfiguration.class)
    static class TestApplication {
    }
}

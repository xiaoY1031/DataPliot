package com.example.harness.tool;

import com.example.harness.security.OperationKind;
import com.example.harness.security.PolicyEngine;
import com.example.harness.security.PolicySnapshot;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityTestSupport;
import com.example.harness.security.ToolAuthorizer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class ExecuteReadonlySqlToolRegistrationTest {

    @Autowired
    private ToolRegistry toolRegistry;

    @Autowired
    private PolicyEngine policyEngine;

    @Autowired
    private ToolAuthorizer toolAuthorizer;

    @Test
    void autoRegistersExecuteReadonlySqlTool() {
        assertInstanceOf(ExecuteReadonlySqlTool.class,
                toolRegistry.find("execute_readonly_sql").orElseThrow());
        assertTrue(toolRegistry.listDefinitions().stream()
                .anyMatch(definition -> "execute_readonly_sql".equals(definition.name())));
    }

    @Test
    void defaultPolicyGrantsSqlQueryOperationToConfiguredPrincipal() {
        SecurityContext context = SecurityTestSupport.context("execute_readonly_sql");
        PolicySnapshot snapshot = policyEngine.acquireSnapshot();

        assertTrue(toolAuthorizer.authorize(
                context, OperationKind.SQL_QUERY, snapshot).allowed());
    }
}

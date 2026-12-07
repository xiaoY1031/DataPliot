package com.example.harness.tool;

import com.example.harness.security.gateway.SecurityGateway;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Field;
import java.sql.Connection;
import java.util.Arrays;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ExecuteReadonlySqlToolArchitectureTest {

    @Test
    void toolDependsOnlyOnSecurityGatewayForDatabaseExecution() {
        Set<Class<?>> fieldTypes = Arrays.stream(ExecuteReadonlySqlTool.class.getDeclaredFields())
                .filter(field -> !java.lang.reflect.Modifier.isStatic(field.getModifiers()))
                .map(Field::getType)
                .collect(java.util.stream.Collectors.toSet());

        assertEquals(Set.of(SecurityGateway.class), fieldTypes);
        assertFalse(fieldTypes.contains(DataSource.class));
        assertFalse(fieldTypes.contains(Connection.class));
        assertFalse(fieldTypes.contains(ReadonlySqlValidator.class));
        assertFalse(fieldTypes.stream()
                .anyMatch(type -> type.getSimpleName().equals("ReadonlyQueryExecutor")));
        assertEquals(Set.of(SecurityGateway.class),
                Set.of(ExecuteReadonlySqlTool.class.getDeclaredConstructors()[0]
                        .getParameterTypes()));
    }
}

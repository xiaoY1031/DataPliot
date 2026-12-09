package com.example.harness.tool;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PythonExecutionArchitectureTest {

    private static final Path MAIN_SOURCE = Path.of("src", "main", "java");
    private static final Path TOOL_SOURCE = MAIN_SOURCE.resolve(Path.of(
            "com", "example", "harness", "tool"));

    @Test
    void processCreationExistsOnlyInTheLocalProcessRunner() throws Exception {
        List<Path> javaSources;
        try (Stream<Path> paths = Files.walk(MAIN_SOURCE)) {
            javaSources = paths.filter(path -> path.toString().endsWith(".java")).toList();
        }

        List<Path> processCreationSources = javaSources.stream()
                .filter(path -> contains(path, "new ProcessBuilder("))
                .toList();
        assertEquals(
                List.of(TOOL_SOURCE.resolve("PythonProcessRunner.java")),
                processCreationSources);
        assertTrue(javaSources.stream()
                .noneMatch(path -> contains(path, "Runtime.getRuntime().exec(")));
    }

    @Test
    void concreteLocalRunnerIsConstructedOnlyByLocalBackend() throws Exception {
        List<Path> javaSources;
        try (Stream<Path> paths = Files.walk(TOOL_SOURCE)) {
            javaSources = paths.filter(path -> path.toString().endsWith(".java")).toList();
        }

        List<Path> constructorCallers = javaSources.stream()
                .filter(path -> contains(path, "new PythonProcessRunner("))
                .toList();
        assertEquals(
                List.of(TOOL_SOURCE.resolve("LocalProcessPythonExecutionBackend.java")),
                constructorCallers);
    }

    @Test
    void businessRunnersDependOnlyOnExecutionBackend() {
        for (Class<?> runner : List.of(PythonAnalysisRunner.class, ChartGenerationRunner.class)) {
            assertTrue(Stream.of(runner.getDeclaredFields())
                    .filter(field -> !Modifier.isStatic(field.getModifiers()))
                    .noneMatch(field -> field.getType() == PythonProcessRunner.class));
            assertTrue(Stream.of(runner.getDeclaredConstructors())
                    .flatMap(constructor -> Stream.of(constructor.getParameterTypes()))
                    .noneMatch(type -> type == PythonProcessRunner.class));
            assertTrue(Stream.of(runner.getDeclaredFields())
                    .anyMatch(field -> field.getType().getName()
                            .equals("org.springframework.beans.factory.ObjectProvider")));
        }
    }

    @Test
    void localRunnerIsNotAComponentOrPubliclyVisibleType() {
        assertFalse(Modifier.isPublic(PythonProcessRunner.class.getModifiers()));
        assertFalse(Stream.of(PythonProcessRunner.class.getAnnotations())
                .anyMatch(annotation -> annotation.annotationType().getName()
                        .equals("org.springframework.stereotype.Component")));
        assertTrue(Stream.of(PythonProcessRunner.class.getDeclaredConstructors())
                .noneMatch(constructor -> Modifier.isPublic(constructor.getModifiers())));
    }

    private boolean contains(Path path, String text) {
        try {
            return Files.readString(path).contains(text);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Unable to read source " + path, e);
        }
    }
}

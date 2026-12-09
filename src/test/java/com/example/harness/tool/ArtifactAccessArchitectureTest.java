package com.example.harness.tool;

import com.example.harness.security.ArtifactAccessContext;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArtifactAccessArchitectureTest {

    @Test
    void artifactStoreHasNoNakedIdOnlyReadEntry() {
        List<Method> reads = Arrays.stream(ChartArtifactStore.class.getDeclaredMethods())
                .filter(method -> method.getName().equals("read"))
                .toList();

        assertEquals(1, reads.size());
        assertEquals(List.of(String.class, ArtifactAccessContext.class),
                List.of(reads.get(0).getParameterTypes()));
        assertTrue(Modifier.isPublic(reads.get(0).getModifiers()));
    }

    @Test
    void artifactMetadataIsImmutableAndDoesNotExposeStoragePath() {
        assertTrue(ChartArtifactStore.ChartArtifact.class.isRecord());
        assertTrue(Arrays.stream(ChartArtifactStore.ChartArtifact.class.getRecordComponents())
                .anyMatch(component -> component.getName().equals("principalId")));
        assertTrue(Arrays.stream(ChartArtifactStore.ChartArtifact.class.getRecordComponents())
                .anyMatch(component -> component.getName().equals("taskId")));
        assertTrue(Arrays.stream(ChartArtifactStore.ChartArtifact.class.getRecordComponents())
                .anyMatch(component -> component.getName().equals("requestId")));
        assertFalse(Arrays.stream(ChartArtifactStore.ChartArtifact.class.getRecordComponents())
                .anyMatch(component -> component.getType() == Path.class));
    }

    @Test
    void onlyOneProductionArtifactDownloadControllerExists() throws Exception {
        Path sourceRoot = Path.of("src", "main", "java");
        int mappings = 0;
        try (var files = Files.walk(sourceRoot)) {
            for (Path source : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                String content = Files.readString(source, StandardCharsets.UTF_8);
                if (content.contains("@RequestMapping(\"/api/artifacts")) {
                    mappings++;
                    assertEquals("ChartArtifactController.java", source.getFileName().toString());
                }
            }
        }
        assertEquals(1, mappings);
    }

    @Test
    void artifactStoreDoesNotUseUnauditedReadAllBytesShortcut() throws Exception {
        Path source = Path.of(
                "src", "main", "java", "com", "example", "harness", "tool",
                "ChartArtifactStore.java");
        String content = Files.readString(source, StandardCharsets.UTF_8);

        assertFalse(content.contains("Files.readAllBytes"));
        assertTrue(content.contains("LinkOption.NOFOLLOW_LINKS"));
        assertTrue(content.contains("taskStore.require"));
        assertTrue(content.contains("auditLogger.recordArtifact"));
    }
}

package com.example.harness.controller;

import com.example.harness.security.ArtifactAccessContext;
import com.example.harness.security.ArtifactSecurityAuditEvent;
import com.example.harness.security.Principal;
import com.example.harness.security.SecurityAccessException;
import com.example.harness.security.SecurityAuditEvent;
import com.example.harness.security.SecurityAuditLogger;
import com.example.harness.security.SecurityContext;
import com.example.harness.security.SecurityErrorCode;
import com.example.harness.task.TaskState;
import com.example.harness.task.TaskStore;
import com.example.harness.tool.ChartArtifactStore;
import com.example.harness.tool.ChartGenerationProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.nio.file.Path;
import java.util.Optional;

import static com.example.harness.security.SecurityTestSupport.principal;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ChartArtifactControllerTest {

    @Test
    void servesPngWithSafeHeadersAndReturnsNotFoundForUnknownArtifact() throws Exception {
        ChartArtifactStore store = mock(ChartArtifactStore.class);
        String id = "123e4567-e89b-12d3-a456-426614174000";
        byte[] png = new byte[]{1, 2, 3};
        Instant now = Instant.now();
        Principal principal = principal("artifact-owner");
        ChartArtifactStore.ChartArtifact artifact = new ChartArtifactStore.ChartArtifact(
                id, principal.id(), "task-1", "create-request",
                1200, 720, png.length, now, now.plusSeconds(3600));
        when(store.read(eq(id), any(ArtifactAccessContext.class))).thenReturn(Optional.of(
                new ChartArtifactStore.ChartArtifactContent(artifact, png)));
        when(store.read(eq("missing"), any(ArtifactAccessContext.class)))
                .thenReturn(Optional.empty());
        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new ChartArtifactController(store, () -> principal))
                .build();

        mockMvc.perform(get("/api/artifacts/charts/{id}", id))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/png"))
                .andExpect(content().bytes(png))
                .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string(HttpHeaders.CONTENT_DISPOSITION,
                        "inline; filename=\"" + id + ".png\""));

        mockMvc.perform(get("/api/artifacts/charts/missing"))
                .andExpect(status().isNotFound());
    }

    @Test
    void enforcesPrincipalAndTaskOwnershipAtRealDownloadBoundary(@TempDir Path directory)
            throws Exception {
        Principal owner = principal("artifact-http-owner");
        Principal attacker = principal("artifact-http-attacker");
        TaskStore tasks = new TaskStore();
        TaskState ownerTask = tasks.create(owner, "owner chart");
        TaskState attackerTask = tasks.create(attacker, "attacker chart");
        ChartGenerationProperties properties = new ChartGenerationProperties();
        properties.setOutputDirectory(directory.resolve("artifacts").toString());
        ChartArtifactStore store = new ChartArtifactStore(
                properties, tasks, artifactAuditLogger());
        byte[] png = new byte[]{1, 2, 3};
        ChartArtifactStore.ChartArtifact artifact = store.save(
                new SecurityContext(
                        owner, "generate_chart", "default", ownerTask.taskId(), "create-request"),
                png, 1200, 720);

        MockMvc ownerClient = MockMvcBuilders
                .standaloneSetup(new ChartArtifactController(store, () -> owner))
                .build();
        MockMvc attackerClient = MockMvcBuilders
                .standaloneSetup(new ChartArtifactController(store, () -> attacker))
                .build();

        ownerClient.perform(get("/api/artifacts/charts/{id}", artifact.id()))
                .andExpect(status().isOk())
                .andExpect(content().bytes(png));
        attackerClient.perform(get("/api/artifacts/charts/{id}", artifact.id())
                        .param("principalId", owner.id())
                        .param("taskId", ownerTask.taskId())
                        .param("attackerTaskId", attackerTask.taskId()))
                .andExpect(status().isNotFound());
    }

    @Test
    void identityResolutionFailureIsDeniedWithoutReadingArtifact() throws Exception {
        ChartArtifactStore store = mock(ChartArtifactStore.class);
        when(store.read(any(), any(ArtifactAccessContext.class))).thenReturn(Optional.empty());
        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new ChartArtifactController(store, () -> {
                    throw new SecurityAccessException(SecurityErrorCode.PRINCIPAL_UNKNOWN);
                }))
                .build();

        mockMvc.perform(get("/api/artifacts/charts/{id}",
                        "123e4567-e89b-12d3-a456-426614174000"))
                .andExpect(status().isNotFound());
    }

    private SecurityAuditLogger artifactAuditLogger() {
        return new SecurityAuditLogger() {
            @Override
            public void record(SecurityAuditEvent event) {
            }

            @Override
            public void recordArtifact(ArtifactSecurityAuditEvent event) {
            }
        };
    }
}

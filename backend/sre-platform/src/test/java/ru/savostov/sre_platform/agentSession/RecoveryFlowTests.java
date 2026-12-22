package ru.savostov.sre_platform.agentSession;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import ru.savostov.sre_platform.recovery.*;
import ru.savostov.sre_platform.discovery.*;
import ru.savostov.sre_platform.model.project.Project;
import ru.savostov.sre_platform.model.server.Server;
import ru.savostov.sre_platform.model.service.ManagedService;
import ru.savostov.sre_platform.repository.*;
import ru.savostov.sre_platform.service.agentSession.execution.OpenRouterClient;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Real HTTP controller, transactions, executor, agent loop and persisted report. Only external I/O is replaced. */
@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:recoveryflow;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
    "sre.agent-session.provider=openrouter", "sre.recovery.enabled=true",
    "sre.recovery.service-id=00000000-0000-0000-0000-000000000001",
    "sre.recovery.verification-seconds=10",
    "sre.recovery.webhook-token=local-test-token-with-at-least-32-characters" })
@AutoConfigureMockMvc
class RecoveryFlowTests {
    @Autowired MockMvc mvc;
    @Autowired RecoverySettings settings;
    @Autowired ProjectRepository projects;
    @Autowired ServerRepository servers;
    @Autowired ManagedServiceRepository services;
    @Autowired ServerSshConnectionRepository connections;
    @Autowired AgentEventRepository events;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @MockitoBean OpenRouterClient client;
    @MockitoBean RecoveryDockerOperations docker;
    UUID serviceId;
    final String container = "a".repeat(64);

    @BeforeEach void setup() {
        Project project = new Project(); project.setName("demo"); project.setDescription("demo"); projects.save(project);
        Server server = new Server(); server.setProject(project); server.setName("vm"); server.setHostname("vm");
        server.setIpAddress("127.0.0.1"); server.setOs("Linux"); servers.save(server);
        ManagedService target = new ManagedService(); target.setProject(project); target.setServer(server); target.setName("Petclinic");
        serviceId = services.save(target).getId(); settings.setServiceId(serviceId);
        ServerSshConnection ssh = new ServerSshConnection(); ssh.setServer(server); ssh.setHost("localhost"); ssh.setPort(22);
        ssh.setUsername("demo"); ssh.setCredentialId("demo"); ssh.setHostKeyFingerprint("SHA256:" + "A".repeat(43)); connections.save(ssh);
        when(docker.inspect(any(), anyString())).thenReturn(new RecoveryDockerOperations.Snapshot(container, settings.getContainerName(), "exited", 137, false, 0, ""));
        when(docker.logs(any(), eq(container))).thenReturn("Application stopped");
        when(docker.healthy(any(), eq(container))).thenReturn(true);
    }
    UUID fire() throws Exception {
        String payload = json.writeValueAsString(Map.of("alerts", List.of(Map.of("status", "firing", "startsAt", Instant.now().minusSeconds(45).toString(),
                "labels", Map.of("alertname", "PetclinicUnavailable", "service_id", serviceId.toString())))));
        var result = mvc.perform(post(RecoveryWebhookFilter.PATH)
                .header("Authorization", "Bearer local-test-token-with-at-least-32-characters")
                .contentType("application/json").content(payload)).andExpect(status().isAccepted()).andReturn();
        return UUID.fromString(json.readTree(result.getResponse().getContentAsString()).path("sessionIds").path(0).asString());
    }
    void await(UUID id, String expected) throws Exception {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
        while (System.nanoTime() < deadline) {
            if (expected.equals(jdbc.queryForObject("select status from agent_session where id=?", String.class, id))) return;
            Thread.sleep(50);
        }
        assertEquals(expected, jdbc.queryForObject("select status from agent_session where id=?", String.class, id));
    }
    OpenRouterClient.Reply tool(String name) {
        return new OpenRouterClient.Reply(json.valueToTree(Map.of("role", "assistant", "tool_calls", List.of(
                Map.of("id", name, "type", "function", "function", Map.of("name", name, "arguments", "{}"))))), "test-model");
    }
    @Test void alertToRecoveryToReportWithoutManualSession() throws Exception {
        var action = new OpenRouterClient.Reply(json.readTree("{\"role\":\"assistant\",\"tool_calls\":[{\"id\":\"start-1\",\"type\":\"function\",\"function\":{\"name\":\"start_container\",\"arguments\":\"{}\"}}]}"), "test-model");
        var report = new OpenRouterClient.Reply(json.readTree("{\"role\":\"assistant\",\"content\":\"Контейнер запущен; health UP. Причина остановки не установлена.\"}"), "test-model");
        when(client.chat(anyList(), anyList())).thenReturn(tool("inspect_container"), tool("container_logs"), action, tool("check_health"), report);
        UUID id = fire();
        await(id, "COMPLETED");
        verify(docker, times(1)).start(any(), eq(container));
        assertEquals(1, jdbc.queryForObject("select recovery_attempts from agent_session where id=?", Integer.class, id));
        assertEquals("RESOLVED", jdbc.queryForObject("select i.status from incident i join agent_session s on s.incident_id=i.id where s.id=?", String.class, id));
        assertTrue(jdbc.queryForObject("select summary from agent_session where id=?", String.class, id).contains("Причина остановки не установлена"));
        assertTrue(events.findByAgentSession_IdOrderBySequenceNumberAsc(id).stream().anyMatch(e -> e.getMessage().contains("Две последовательные")));
    }
    @Test void providerFailureProducesEscalatedIncidentWithEvidenceAndNoMutation() throws Exception {
        when(client.chat(anyList(), anyList())).thenThrow(new OpenRouterClient.Failure("Достигнут лимит OpenRouter"));
        UUID id = fire();
        await(id, "FAILED");
        verify(docker, never()).start(any(), anyString());
        assertEquals("ESCALATED", jdbc.queryForObject("select i.status from incident i join agent_session s on s.incident_id=i.id where s.id=?", String.class, id));
        String report = jdbc.queryForObject("select summary from agent_session where id=?", String.class, id);
        assertTrue(report.contains("Достигнут лимит OpenRouter")); verifyNoInteractions(docker);
    }
}

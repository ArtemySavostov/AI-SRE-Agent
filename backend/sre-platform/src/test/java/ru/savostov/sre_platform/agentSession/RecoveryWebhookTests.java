package ru.savostov.sre_platform.agentSession;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import ru.savostov.sre_platform.recovery.*;
import ru.savostov.sre_platform.discovery.*;
import ru.savostov.sre_platform.model.project.Project;
import ru.savostov.sre_platform.model.server.Server;
import ru.savostov.sre_platform.model.service.ManagedService;
import ru.savostov.sre_platform.repository.*;
import ru.savostov.sre_platform.service.agentSession.AgentSessionService;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
    "spring.datasource.url=jdbc:h2:mem:recovery;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
    "spring.datasource.driver-class-name=org.h2.Driver", "spring.datasource.username=sa", "spring.datasource.password=",
    "spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop",
    "sre.recovery.enabled=true", "sre.recovery.service-id=00000000-0000-0000-0000-000000000001",
    "sre.recovery.webhook-token=local-test-token-with-at-least-32-characters" })
@AutoConfigureMockMvc
class RecoveryWebhookTests {
    private static final String TOKEN = "local-test-token-with-at-least-32-characters";
    @Autowired MockMvc mvc;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired RecoveryStore store;
    @Autowired RecoverySettings settings;
    @Autowired RecoveryAlertRepository receipts;
    @Autowired AgentSessionRepository sessions;
    @Autowired AgentEventRepository events;
    @Autowired ProjectRepository projects;
    @Autowired ServerRepository servers;
    @Autowired ManagedServiceRepository services;
    @Autowired ServerSshConnectionRepository connections;
    @Autowired AgentSessionService lifecycle;
    @MockitoBean RecoveryRunner runner;
    UUID serviceId;

    @BeforeEach void setup() {
        Project project = new Project(); project.setName("demo"); project.setDescription("demo"); projects.save(project);
        Server server = new Server(); server.setProject(project); server.setName("vm"); server.setHostname("vm");
        server.setIpAddress("127.0.0.1"); server.setOs("Linux"); servers.save(server);
        ManagedService target = new ManagedService(); target.setProject(project); target.setServer(server); target.setName("Petclinic");
        serviceId = services.save(target).getId(); settings.setServiceId(serviceId); settings.setEnabled(true);
        ServerSshConnection ssh = new ServerSshConnection(); ssh.setServer(server); ssh.setHost("localhost"); ssh.setPort(22);
        ssh.setUsername("demo"); ssh.setCredentialId("demo"); ssh.setHostKeyFingerprint("SHA256:" + "A".repeat(43)); connections.save(ssh);
    }
    private String payload(String status, Instant at) {
        return "{\"alerts\":[{\"status\":\"" + status + "\",\"startsAt\":\"" + at + "\",\"labels\":{\"alertname\":\"PetclinicUnavailable\",\"service_id\":\"" + serviceId + "\"}}]}";
    }
    @Test void authenticatedWebhookCreatesAndStartsOneSessionWithoutBrowserCsrf() throws Exception {
        Instant start = Instant.now().minusSeconds(45);
        mvc.perform(post(RecoveryWebhookFilter.PATH).header("Authorization", "Bearer " + TOKEN)
                .contentType("application/json").content(payload("firing", start)))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.sessionIds.length()").value(1));
        UUID id = store.accept(start, false);
        verify(runner, timeout(3000).times(1)).run(id);
        assertTrue(lifecycle.isAutomatic(id)); assertTrue(lifecycle.isRunning(id));
        assertEquals(2, events.countByAgentSession_Id(id));
        assertEquals(id, store.accept(start, true));
        assertTrue(lifecycle.isRunning(id)); // resolved notification does not replace verification
        assertEquals(1, sessions.findByService_IdOrderByCreatedAtDescIdDesc(serviceId).size());
    }
    @Test void rejectsMissingWrongTokenForeignTargetAndOversizedPayload() throws Exception {
        mvc.perform(post(RecoveryWebhookFilter.PATH).content("{}")).andExpect(status().isUnauthorized());
        mvc.perform(post(RecoveryWebhookFilter.PATH).header("Authorization", "Bearer wrong").content("{}"))
                .andExpect(status().isUnauthorized());
        mvc.perform(post(RecoveryWebhookFilter.PATH).header("Authorization", "Bearer " + TOKEN).contentType("application/json")
                .content(payload("firing", Instant.now()).replace(serviceId.toString(), UUID.randomUUID().toString())))
                .andExpect(status().isForbidden());
        mvc.perform(post(RecoveryWebhookFilter.PATH).header("Authorization", "Bearer " + TOKEN).content("x".repeat(65537)))
                .andExpect(status().isPayloadTooLarge());
        mvc.perform(post(RecoveryWebhookFilter.PATH).header("Authorization", "Bearer " + TOKEN).content("not json"))
                .andExpect(status().isBadRequest());
        assertTrue(sessions.findByService_IdOrderByCreatedAtDescIdDesc(serviceId).isEmpty());
        verifyNoInteractions(runner);
    }
    @Test void disabledWebhookDoesNotAcceptOrStartWork() throws Exception {
        settings.setEnabled(false);
        mvc.perform(post(RecoveryWebhookFilter.PATH).header("Authorization", "Bearer " + TOKEN).content("{}"))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(runner);
    }
    @Test void resolvedBeforeFiringAndOldDeliveriesNeverStartRecovery() {
        Instant start = Instant.now().minusSeconds(60);
        assertNull(store.accept(start, true));
        assertNull(store.accept(start, false));
        assertNull(store.accept(start.minusSeconds(30), false));
        verifyNoInteractions(runner);
    }
    @Test void concurrentDuplicateDeliveriesAreSerializedAndAttemptIsAtMostOnce() throws Exception {
        Instant start = Instant.now().minusSeconds(60);
        try (var pool = Executors.newFixedThreadPool(4)) {
            List<Future<UUID>> calls = new ArrayList<>();
            for (int i = 0; i < 4; i++) calls.add(pool.submit(() -> store.accept(start, false)));
            UUID id = calls.getFirst().get(5, TimeUnit.SECONDS);
            for (var call : calls) assertEquals(id, call.get(5, TimeUnit.SECONDS));
            assertTrue(lifecycle.claimRecovery(id, "a".repeat(64)));
            assertFalse(lifecycle.claimRecovery(id, "a".repeat(64)));
            assertEquals(id, store.accept(start.plusSeconds(5), false));
            lifecycle.finishRecovery(id, true, "Проверки UP");
            assertEquals(id, store.accept(start, false));
            assertFalse(lifecycle.claimRecovery(id, "a".repeat(64)));
            assertEquals(1, sessions.findByService_IdOrderByCreatedAtDescIdDesc(serviceId).size());
        }
    }
    @Test void failedExecutionEscalatesIncidentAndReplayDoesNotRestartIt() {
        Instant start = Instant.now().minusSeconds(60);
        UUID id = store.accept(start, false);
        lifecycle.fail(id, "Backend перезапущен");
        assertEquals("ESCALATED", jdbc.queryForObject("select i.status from incident i join agent_session s on s.incident_id=i.id where s.id=?", String.class, id));
        assertEquals(id, store.accept(start, false));
        assertFalse(lifecycle.isRunning(id));
    }

    @Test void otherEndpointsStillRequireAuthentication() throws Exception {
        mvc.perform(get("/api/services/" + serviceId + "/agent-sessions")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/services/" + serviceId + "/agent-sessions").header("Authorization", "Bearer " + TOKEN))
                .andExpect(status().isForbidden());
    }
}

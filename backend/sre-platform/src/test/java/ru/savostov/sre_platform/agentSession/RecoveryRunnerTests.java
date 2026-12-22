package ru.savostov.sre_platform.agentSession;

import org.junit.jupiter.api.*;
import ru.savostov.sre_platform.recovery.*;
import ru.savostov.sre_platform.discovery.*;
import ru.savostov.sre_platform.service.agentSession.AgentSessionService;
import ru.savostov.sre_platform.service.agentSession.execution.OpenRouterClient;
import tools.jackson.databind.json.JsonMapper;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class RecoveryRunnerTests {
    final UUID id = UUID.randomUUID();
    final String container = "a".repeat(64);
    final RecoverySettings settings = new RecoverySettings();
    final RecoveryStore store = mock(RecoveryStore.class);
    final AgentSessionService lifecycle = mock(AgentSessionService.class);
    final RecoveryDockerOperations docker = mock(RecoveryDockerOperations.class);
    final OpenRouterClient client = mock(OpenRouterClient.class);
    final JsonMapper json = JsonMapper.builder().build();
    final RecoveryStore.Context context = new RecoveryStore.Context("petclinic-demo-app-1", Instant.now(),
            new DiscoveryModels.ConnectionSettings("vm", 22, "demo", "demo", "SHA256:" + "A".repeat(43)));
    final RecoveryRunner runner = new RecoveryRunner(settings, store, lifecycle, docker, client, json);

    @BeforeEach void setup() {
        settings.setVerificationSeconds(5);
        when(store.context(id)).thenReturn(context);
        when(lifecycle.isRunning(id)).thenReturn(true);
        when(lifecycle.recordStage(eq(id), anyString())).thenReturn(true);
        when(lifecycle.recordEvent(eq(id), any(), anyString())).thenReturn(true);
        when(lifecycle.claimRecovery(eq(id), eq(container))).thenReturn(true, false);
        when(docker.inspect(any(), anyString())).thenReturn(new RecoveryDockerOperations.Snapshot(container, context.containerName(), "exited", 137, false, 0, ""));
        when(docker.logs(any(), eq(container))).thenReturn("demo stopped");
    }
    OpenRouterClient.Reply tool(String name, String args) {
        return new OpenRouterClient.Reply(json.readTree("{\"role\":\"assistant\",\"tool_calls\":[{\"id\":\"call-1\",\"type\":\"function\",\"function\":{\"name\":\"" + name + "\",\"arguments\":" + json.writeValueAsString(args) + "}}]}"), "test-model");
    }
    OpenRouterClient.Reply report() {
        return new OpenRouterClient.Reply(json.readTree("{\"role\":\"assistant\",\"content\":\"Приложение восстановлено\"}"), "test-model");
    }
    @Test void modelCannotDeclareRecoveryWithoutVerification() {
        when(client.chat(anyList(), anyList())).thenReturn(report());
        runner.run(id);
        verify(docker, never()).start(any(), anyString());
        verify(lifecycle).finishRecovery(eq(id), eq(false), contains("требуется вмешательство"));
    }
    @Test void forgedArgumentsCannotReachSsh() {
        when(client.chat(anyList(), anyList())).thenReturn(tool("start_container", "{\"command\":\"rm -rf /\"}"));
        runner.run(id);
        verify(docker, never()).start(any(), anyString());
        verify(lifecycle).finishRecovery(eq(id), eq(false), anyString());
    }
    @Test void runningOrReplacedContainerIsNotStarted() {
        when(docker.inspect(any(), anyString())).thenReturn(new RecoveryDockerOperations.Snapshot(container, context.containerName(), "running", 0, false, 0, ""));
        when(client.chat(anyList(), anyList())).thenReturn(tool("inspect_container", "{}"), tool("start_container", "{}"), tool("check_health", "{}"), report());
        runner.run(id);
        verify(docker, never()).start(any(), anyString());
        verify(lifecycle, never()).claimRecovery(any(), anyString());
    }
    @Test void cancelledSessionDoesNotTouchInfrastructure() {
        when(lifecycle.isRunning(id)).thenReturn(false);
        runner.run(id);
        verifyNoInteractions(docker, client);
    }
    @Test void failedHealthEscalatesAndDoesNotRetryStart() {
        when(client.chat(anyList(), anyList())).thenReturn(tool("inspect_container", "{}"), tool("start_container", "{}"), tool("check_health", "{}"), tool("start_container", "{}"), report());
        when(docker.healthy(any(), anyString())).thenReturn(false);
        runner.run(id);
        verify(docker, times(1)).start(any(), eq(container));
        verify(lifecycle).finishRecovery(eq(id), eq(false), contains("Приложение не подтвердило доступность"));
    }
    @Test void successfulStartRequiresTwoHealthChecksAndFinalConfirmation() {
        settings.setVerificationSeconds(10);
        when(client.chat(anyList(), anyList())).thenReturn(tool("inspect_container", "{}"), tool("start_container", "{}"), tool("check_health", "{}"), report());
        when(docker.healthy(any(), anyString())).thenReturn(true);
        runner.run(id);
        verify(docker, times(1)).start(any(), eq(container));
        verify(docker, times(3)).healthy(any(), eq(container));
        verify(lifecycle).finishRecovery(eq(id), eq(true), contains("Две последовательные проверки"));
    }
    @Test void diagnosticsAreRequestedByModelAndOomMemoryIsCheckedAgainAfterStart() {
        settings.setVerificationSeconds(10);
        when(docker.inspect(any(), anyString())).thenReturn(new RecoveryDockerOperations.Snapshot(container, context.containerName(), "exited", 137, true, 0, "2026-12-10T10:00:00Z"));
        when(docker.hostMemory(any())).thenReturn("MemAvailable: 1000000 kB", "MemAvailable: 900000 kB");
        when(docker.containerMemory(any(), anyString())).thenReturn("memoryLimitBytes=536870912 state=exited", "memoryUsage=200MiB memoryPercent=40%");
        when(docker.healthy(any(), anyString())).thenReturn(true);
        when(client.chat(anyList(), anyList())).thenReturn(
                tool("inspect_container", "{}"), tool("container_logs", "{}"), tool("host_memory", "{}"),
                tool("container_memory", "{}"), tool("start_container", "{}"), tool("check_health", "{}"),
                tool("host_memory", "{}"), tool("container_memory", "{}"), report());
        runner.run(id);
        var order = inOrder(client, docker);
        order.verify(client).chat(anyList(), anyList());
        order.verify(docker).inspect(any(), anyString());
        order.verify(client).chat(argThat(messages -> messages.stream().anyMatch(m -> "tool".equals(m.get("role")) && m.get("content").toString().contains("oomKilled"))), anyList());
        order.verify(docker).logs(any(), eq(container));
        order.verify(docker).hostMemory(any());
        order.verify(docker).containerMemory(any(), eq(container));
        order.verify(docker).start(any(), eq(container));
        order.verify(docker, times(2)).healthy(any(), eq(container));
        order.verify(docker).hostMemory(any());
        order.verify(docker).containerMemory(any(), eq(container));
        verify(lifecycle).finishRecovery(eq(id), eq(true), contains("900000"));
    }

    @Test void startWithoutInspectReturnsFeedbackWithoutTouchingDocker() {
        when(client.chat(anyList(), anyList())).thenReturn(tool("start_container", "{}"), report());
        runner.run(id);
        verifyNoInteractions(docker);
        verify(lifecycle).finishRecovery(eq(id), eq(false), contains("Сначала вызови inspect_container"));
    }

    @Test void replacedContainerCannotBeStarted() {
        when(docker.inspect(any(), anyString())).thenReturn(
                new RecoveryDockerOperations.Snapshot(container, context.containerName(), "exited", 0, false, 0, ""),
                new RecoveryDockerOperations.Snapshot("b".repeat(64), context.containerName(), "exited", 0, false, 0, ""));
        when(client.chat(anyList(), anyList())).thenReturn(tool("inspect_container", "{}"), tool("start_container", "{}"), report());
        runner.run(id);
        verify(docker, never()).start(any(), anyString());
        verify(lifecycle).finishRecovery(eq(id), eq(false), contains("контейнер был заменён"));
    }

    @Test void startAloneCannotResolveIncident() {
        when(client.chat(anyList(), anyList())).thenReturn(tool("inspect_container", "{}"), tool("start_container", "{}"), report());
        runner.run(id);
        verify(docker).start(any(), eq(container));
        verify(docker, never()).healthy(any(), anyString());
        verify(lifecycle).finishRecovery(eq(id), eq(false), anyString());
    }

    @Test void diagnosticFailureIsReturnedToModelAndAnotherToolCanRun() {
        when(docker.logs(any(), anyString())).thenThrow(new DiscoveryException("SSH_TIMEOUT", "untrusted error"));
        when(docker.hostMemory(any())).thenReturn("MemAvailable: 1000000 kB");
        when(client.chat(anyList(), anyList())).thenReturn(tool("inspect_container", "{}"), tool("container_logs", "{}"), tool("host_memory", "{}"), report());
        runner.run(id);
        verify(docker).hostMemory(any());
        verify(lifecycle).finishRecovery(eq(id), eq(false), contains("SSH_TIMEOUT"));
        verify(docker, never()).start(any(), anyString());
    }

}

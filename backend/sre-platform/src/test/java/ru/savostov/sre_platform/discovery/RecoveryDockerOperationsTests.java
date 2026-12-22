package ru.savostov.sre_platform.discovery;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class RecoveryDockerOperationsTests {
    final SshTransport ssh = mock(SshTransport.class);
    final RecoveryDockerOperations docker = new RecoveryDockerOperations(ssh, JsonMapper.builder().build());
    final DiscoveryModels.ConnectionSettings settings = new DiscoveryModels.ConnectionSettings("vm", 22, "demo", "demo", "SHA256:" + "A".repeat(43));
    final String id = "a".repeat(64);

    @Test void rejectsShellInputBeforeOpeningSsh() {
        for (String input : new String[]{";touch /tmp/x", "$(id)", "-all", "../app", "app'", ""}) {
            assertThrows(IllegalArgumentException.class, () -> docker.inspect(settings, input));
            assertThrows(IllegalArgumentException.class, () -> docker.start(settings, input));
            assertThrows(IllegalArgumentException.class, () -> docker.containerMemory(settings, input));
            assertThrows(IllegalArgumentException.class, () -> docker.healthy(settings, input));
        }
        verifyNoInteractions(ssh);
    }
    @Test void inspectOnlyReadsSelectedFieldsAndPinsIdentity() {
        when(ssh.recovery(eq(settings), anyString())).thenReturn("{\"id\":\"" + id + "\",\"name\":\"/petclinic\",\"state\":\"exited\",\"exitCode\":137,\"oomKilled\":true,\"restartCount\":2}");
        var snapshot = docker.inspect(settings, "petclinic");
        assertTrue(snapshot.stopped()); assertTrue(snapshot.oomKilled()); assertEquals(id, snapshot.id());
        var command = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(ssh).recovery(eq(settings), command.capture());
        assertFalse(command.getValue().contains(".Config.Env"));
        assertTrue(command.getValue().endsWith("-- 'petclinic'"));
        assertThrows(IllegalStateException.class, () -> docker.inspect(settings, "other"));
    }
    @Test void mutationIsOnlyStartByImmutableIdWithRemoteStateGuard() {
        docker.start(settings, id);
        var command = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(ssh).recovery(eq(settings), command.capture());
        assertTrue(command.getValue().contains("exited|created) docker start -- '" + id + "'"));
        assertFalse(command.getValue().contains("docker restart"));
    }
    @Test void healthRequiresApplicationUpNotJustCommandSuccess() {
        when(ssh.recovery(eq(settings), anyString())).thenReturn("{\"status\":\"DOWN\"}", "{\"status\":\"UP\"}");
        assertFalse(docker.healthy(settings, id)); assertTrue(docker.healthy(settings, id));
        verify(ssh, times(2)).recovery(eq(settings), contains("http://127.0.0.1:8081/actuator/health"));
    }
    @Test void logsAreBoundedAndCommonSecretsMasked() {
        when(ssh.recovery(eq(settings), anyString())).thenReturn("password=private-value\ntoken=private-token\n" + "x".repeat(20000));
        String logs = docker.logs(settings, id);
        assertFalse(logs.contains("private-value")); assertFalse(logs.contains("private-token"));
        assertTrue(logs.length() < 16200); assertTrue(logs.contains("обрезаны"));
    }
    @Test void memoryDiagnosticsUseHostAvailabilityAndPinnedContainerLimit() {
        when(ssh.recovery(eq(settings), anyString())).thenReturn("MemAvailable: 1024 kB", "memoryLimitBytes=0 state=exited");
        assertTrue(docker.hostMemory(settings).contains("MemAvailable"));
        assertTrue(docker.containerMemory(settings, id).contains("memoryLimitBytes=0"));
        verify(ssh).recovery(eq(settings), contains("/proc/meminfo"));
        verify(ssh).recovery(eq(settings), contains("memoryLimitBytes={{.HostConfig.Memory}}"));
        verify(ssh).recovery(eq(settings), contains("docker stats --no-stream"));
    }

}

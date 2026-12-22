package ru.savostov.sre_platform.discovery;

import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.JsonNode;

/** No model-supplied shell, paths, URLs, container names or IDs are accepted. */
@Component
public class RecoveryDockerOperations {
    private final SshTransport ssh;
    private final ObjectMapper json;
    public RecoveryDockerOperations(SshTransport ssh, ObjectMapper json) { this.ssh = ssh; this.json = json; }

    public Snapshot inspect(DiscoveryModels.ConnectionSettings connection, String name) {
        if (name == null || !name.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")) throw new IllegalArgumentException("Invalid container name");
        String output = ssh.recovery(connection, "docker inspect --type container --format '{\"id\":{{json .Id}},\"name\":{{json .Name}},\"state\":{{json .State.Status}},\"exitCode\":{{.State.ExitCode}},\"oomKilled\":{{.State.OOMKilled}},\"restartCount\":{{.RestartCount}},\"finishedAt\":{{json .State.FinishedAt}}}' -- '" + name + "'");
        JsonNode node = json.readTree(output);
        String id = node.path("id").asString("");
        requireId(id);
        if (!("/" + name).equals(node.path("name").asString(""))) throw new IllegalStateException("Container identity mismatch");
        return new Snapshot(id, name, node.path("state").asString(""), node.path("exitCode").asInt(),
                node.path("oomKilled").asBoolean(), node.path("restartCount").asInt(), node.path("finishedAt").asString(""));
    }

    public String logs(DiscoveryModels.ConnectionSettings connection, String id) {
        requireId(id);
        String output = ssh.recovery(connection, "docker logs --tail 200 --since 15m --timestamps '" + id + "' 2>&1");
        // Minimize demo evidence sent to the model; redaction is best effort, not a general secret scanner.
        output = output.replaceAll("(?i)(password|passwd|token|secret|authorization|api[_-]?key)([\\s\"':=]+)[^\\s,;]+", "$1$2[REDACTED]");
        return output.length() > 16000 ? output.substring(0, 16000) + "\n[Логи обрезаны до 16000 символов]" : output;
    }

    public String hostMemory(DiscoveryModels.ConnectionSettings connection) {
        return ssh.recovery(connection, "LC_ALL=C awk '/^(MemTotal|MemAvailable|SwapTotal|SwapFree):/ {print}' /proc/meminfo");
    }

    public String containerMemory(DiscoveryModels.ConnectionSettings connection, String id) {
        requireId(id);
        return ssh.recovery(connection, "set -eu\ndocker inspect --type container --format 'memoryLimitBytes={{.HostConfig.Memory}} memorySwapBytes={{.HostConfig.MemorySwap}} state={{.State.Status}}' '" + id
                + "'\nstate=$(docker inspect --type container --format '{{.State.Status}}' '" + id
                + "')\nif [ \"$state\" = running ]; then docker stats --no-stream --format 'memoryUsage={{.MemUsage}} memoryPercent={{.MemPerc}}' '" + id
                + "'; else echo 'Live memory usage unavailable: container is not running'; fi");
    }

    public void start(DiscoveryModels.ConnectionSettings connection, String id) {
        requireId(id);
        // Recheck stopped state immediately on the remote host; never restart a running container.
        ssh.recovery(connection, "set -eu\nstate=$(docker inspect --type container --format '{{.State.Status}}' '" + id
                + "')\ncase \"$state\" in exited|created) docker start -- '" + id + "';; *) exit 42;; esac");
    }

    public boolean healthy(DiscoveryModels.ConnectionSettings connection, String id) {
        requireId(id);
        String output = ssh.recovery(connection, "docker exec '" + id
                + "' curl --fail --silent --show-error --max-time 5 http://127.0.0.1:8081/actuator/health");
        return "UP".equals(json.readTree(output).path("status").asString(""));
    }

    private static void requireId(String id) {
        if (id == null || !id.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid immutable container ID");
    }
    public record Snapshot(String id, String name, String state, int exitCode, boolean oomKilled, int restartCount, String finishedAt) {
        public boolean stopped() { return "exited".equals(state) || "created".equals(state); }
    }
}

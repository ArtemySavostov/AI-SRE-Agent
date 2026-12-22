package ru.savostov.sre_platform.recovery;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import java.io.IOException;

@RestController
public class RecoveryWebhookController {
    private final RecoveryStore store;
    private final RecoverySettings settings;
    private final ObjectMapper json;
    public RecoveryWebhookController(RecoveryStore store, RecoverySettings settings, ObjectMapper json) {
        this.store = store; this.settings = settings; this.json = json;
    }

    @PostMapping(RecoveryWebhookFilter.PATH)
    public ResponseEntity<?> receive(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(65537);
        if (body.length > 65536) return ResponseEntity.status(413).build();
        List<Delivery> valid = new ArrayList<>();
        try {
            var root = json.readTree(body);
            var alerts = root.path("alerts");
            if (!alerts.isArray() || alerts.isEmpty() || alerts.size() > 20) throw new IllegalArgumentException();
            for (var alert : alerts) {
                String name = alert.path("labels").path("alertname").asString("");
                String service = alert.path("labels").path("service_id").asString("");
                if (!"PetclinicUnavailable".equals(name) || !Objects.toString(settings.getServiceId(), "").equals(service))
                    return ResponseEntity.status(403).body(Map.of("message", "Алерт не соответствует разрешённому сервису"));
                String status = alert.path("status").asString("");
                if (!Set.of("firing", "resolved").contains(status)) throw new IllegalArgumentException();
                Instant start = Instant.parse(alert.path("startsAt").asString(""));
                if (start.isAfter(Instant.now().plusSeconds(60)) || start.isBefore(Instant.now().minus(Duration.ofDays(7))))
                    throw new IllegalArgumentException();
                valid.add(new Delivery(start, status.equals("resolved")));
            }
        } catch (RuntimeException e) { return ResponseEntity.badRequest().body(Map.of("message", "Некорректный webhook Alertmanager")); }
        List<UUID> ids = new ArrayList<>();
        for (var delivery : valid) {
            UUID id = store.accept(delivery.start(), delivery.resolved());
            if (id != null && !ids.contains(id)) ids.add(id);
        }
        return ResponseEntity.accepted().body(Map.of("sessionIds", ids));
    }
    private record Delivery(Instant start, boolean resolved) { }
}

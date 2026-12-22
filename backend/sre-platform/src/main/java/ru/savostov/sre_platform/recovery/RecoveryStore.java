package ru.savostov.sre_platform.recovery;

import jakarta.persistence.EntityManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.savostov.sre_platform.discovery.*;
import ru.savostov.sre_platform.model.incident.Incident;
import ru.savostov.sre_platform.repository.*;
import ru.savostov.sre_platform.service.agentSession.AgentSessionService;
import java.time.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@Service
public class RecoveryStore {
    private final RecoverySettings settings;
    private final ManagedServiceRepository services;
    private final AgentSessionRepository sessions;
    private final RecoveryAlertRepository alerts;
    private final ServerSshConnectionRepository connections;
    private final AgentSessionService lifecycle;
    private final EntityManager em;

    public RecoveryStore(RecoverySettings settings, ManagedServiceRepository services, AgentSessionRepository sessions,
            RecoveryAlertRepository alerts, ServerSshConnectionRepository connections, AgentSessionService lifecycle, EntityManager em) {
        this.settings = settings; this.services = services; this.sessions = sessions; this.alerts = alerts;
        this.connections = connections; this.lifecycle = lifecycle; this.em = em;
    }

    @Transactional
    public UUID accept(Instant startsAt, boolean resolved) {
        if (!settings.isEnabled()) throw new IllegalStateException("Recovery is disabled");
        settings.validate();
        // Serialize all deliveries for this service, including multiple backend instances.
        var target = services.lockById(settings.getServiceId()).orElseThrow(() -> new IllegalStateException("Recovery service does not exist"));
        if (target.getServer() == null || !connections.existsById(target.getServer().getId()))
            throw new IllegalStateException("Recovery service has no SSH connection");
        String key = key(target.getId(), startsAt);
        var existing = alerts.findById(key);
        if (existing.isPresent()) {
            if (resolved) existing.get().setResolved(true);
            return existing.get().getSession() == null ? null : existing.get().getSession().getId();
        }
        var receipt = new RecoveryAlert();
        receipt.setId(key); receipt.setServiceId(target.getId()); receipt.setStartedAt(startsAt);
        receipt.setReceivedAt(Instant.now()); receipt.setResolved(resolved); receipt.setContainerName(settings.getContainerName());
        var latest = alerts.findFirstByServiceIdOrderByStartedAtDesc(target.getId());
        boolean stale = latest.isPresent() && !startsAt.isAfter(latest.get().getStartedAt());
        if (!resolved && !stale) {
            var active = sessions.findByService_IdOrderByCreatedAtDescIdDesc(target.getId()).stream()
                    .filter(s -> s.getIncident() != null &&
                        Set.of(ru.savostov.sre_platform.model.agentSession.AgentSessionStatus.RUNNING,
                               ru.savostov.sre_platform.model.agentSession.AgentSessionStatus.WAITING_APPROVAL).contains(s.getStatus()))
                    .findFirst();
            if (active.isPresent()) receipt.setSession(active.get());
            else {
                var incident = new Incident();
                incident.setProject(target.getProject()); incident.setManagedService(target);
                incident.setTitle("Petclinic недоступен");
                incident.setDescription("Автоматический алерт PetclinicUnavailable; начало " + startsAt);
                incident.setSeverity(Incident.Severity.HIGH);
                incident.setStatus(Incident.IncidentStatus.INVESTIGATING);
                incident.setStartedAt(LocalDateTime.ofInstant(startsAt, ZoneOffset.UTC));
                em.persist(incident);
                UUID id = lifecycle.createAutomatic(target, incident);
                receipt.setSession(sessions.getReferenceById(id));
            }
        }
        alerts.save(receipt);
        return receipt.getSession() == null ? null : receipt.getSession().getId();
    }

    @Transactional(readOnly = true)
    public Context context(UUID sessionId) {
        var receipt = alerts.findFirstBySession_Id(sessionId).orElseThrow();
        var session = sessions.findById(sessionId).orElseThrow();
        if (!settings.isEnabled() || !settings.getServiceId().equals(session.getService().getId())
                || !settings.getContainerName().equals(receipt.getContainerName()))
            throw new IllegalStateException("Recovery target is no longer authorized");
        var serverId = session.getService().getServer().getId();
        return new Context(receipt.getContainerName(), receipt.getStartedAt(), connections.findById(serverId).orElseThrow().settings());
    }

    private static String key(UUID service, Instant start) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((service + "/" + start).getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    public record Context(String containerName, Instant alertStartedAt, DiscoveryModels.ConnectionSettings ssh) { }
}

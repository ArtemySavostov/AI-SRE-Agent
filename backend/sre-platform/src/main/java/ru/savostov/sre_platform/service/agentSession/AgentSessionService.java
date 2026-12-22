package ru.savostov.sre_platform.service.agentSession;

import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import ru.savostov.sre_platform.metrics.ProjectMetricsAccess;
import ru.savostov.sre_platform.model.agentSession.*;
import ru.savostov.sre_platform.model.agentEvent.*;
import ru.savostov.sre_platform.model.service.ManagedService;
import ru.savostov.sre_platform.repository.*;
import java.util.*;
import static ru.savostov.sre_platform.model.agentSession.AgentSessionStatus.*;
import static ru.savostov.sre_platform.model.agentEvent.AgentEventType.*;
import static ru.savostov.sre_platform.service.agentSession.AgentSessionDtos.*;

@Service
@Transactional(readOnly = true)
public class AgentSessionService {
    private final AgentSessionRepository sessions;
    private final AgentEventRepository events;
    private final ManagedServiceRepository services;
    private final ProjectMetricsAccess access;
    private final ApplicationEventPublisher publisher;

    public AgentSessionService(AgentSessionRepository sessions, AgentEventRepository events,
            ManagedServiceRepository services, ProjectMetricsAccess access, ApplicationEventPublisher publisher) {
        this.sessions = sessions; this.events = events; this.services = services; this.access = access; this.publisher = publisher;
    }

    @Transactional
    public SessionResponse create(UUID serviceId) {
        AgentSession session = sessions.saveAndFlush(new AgentSession(authorizedService(serviceId)));
        append(session, SESSION_CREATED, "Сессия создана. Тестовая задача: подготовить план диагностики без доступа к инфраструктуре.");
        return SessionResponse.from(session);
    }

    @Transactional
    public SessionResponse start(UUID id) {
        AgentSession session = authorizedSession(id, true);
        if (session.getStatus() != PENDING) throw new IllegalStateException("Запуск возможен только из PENDING");
        transition(session, RUNNING, SESSION_STARTED, "Тестовое исполнение запущено", null, null);
        publisher.publishEvent(new StartRequested(id));
        return SessionResponse.from(session);
    }

    @Transactional
    public SessionResponse cancel(UUID id) {
        AgentSession session = authorizedSession(id, true);
        transition(session, CANCELLED, SESSION_CANCELLED, "Сессия отменена пользователем", null, null);
        return SessionResponse.from(session);
    }

    public SessionResponse get(UUID id) { return SessionResponse.from(authorizedSession(id, false)); }
    public List<SessionResponse> history(UUID serviceId) {
        authorizedService(serviceId);
        return sessions.findByService_IdOrderByCreatedAtDescIdDesc(serviceId).stream().map(SessionResponse::from).toList();
    }
    public List<EventResponse> events(UUID id) {
        authorizedSession(id, false);
        return events.findByAgentSession_IdOrderBySequenceNumberAsc(id).stream().map(EventResponse::from).toList();
    }

    // Internal worker operations: every stage uses a short, independent transaction and the same row lock as the API.
    @Transactional
    public boolean recordMockStage(UUID id, String message) {
        return recordStage(id, message);
    }

    @Transactional
    public boolean recordStage(UUID id, String message) {
        AgentSession session = locked(id);
        if (session.getStatus() != RUNNING) return false;
        append(session, DIAGNOSTIC_STARTED, message);
        return true;
    }

    @Transactional
    public boolean complete(UUID id, String summary) {
        AgentSession session = locked(id);
        if (session.getStatus() != RUNNING) return false;
        transition(session, COMPLETED, SESSION_COMPLETED, "Ответ модели получен. Тестовый запуск завершён", summary, null);
        return true;
    }

    @Transactional
    public boolean complete(UUID id) {
        AgentSession session = locked(id);
        if (session.getStatus() != RUNNING) return false;
        transition(session, COMPLETED, SESSION_COMPLETED, "Mock-исполнение завершено",
                "Тестовый запуск завершён. Метрики и логи не собирались; AI-анализ и восстановление не выполнялись.", null);
        return true;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void fail(UUID id, String safeMessage) {
        AgentSession session = locked(id);
        if (session.getStatus() != RUNNING && session.getStatus() != WAITING_APPROVAL) return;
        transition(session, FAILED, SESSION_FAILED, safeMessage, null, safeMessage);
    }

    public boolean isAutomatic(UUID id) {
        return sessions.findById(id).orElseThrow().getIncident() != null;
    }

    public boolean isRunning(UUID id) {
        return sessions.findById(id).map(s -> s.getStatus() == RUNNING).orElse(false);
    }

    @Transactional
    public UUID createAutomatic(ManagedService target, ru.savostov.sre_platform.model.incident.Incident incident) {
        AgentSession session = sessions.saveAndFlush(new AgentSession(target, incident));
        append(session, SESSION_CREATED, "Получен алерт PetclinicUnavailable. Инцидент: " + incident.getId());
        transition(session, RUNNING, SESSION_STARTED, "Автоматическое расследование запущено", null, null);
        publisher.publishEvent(new StartRequested(session.getId()));
        return session.getId();
    }

    @Transactional
    public boolean recordEvent(UUID id, AgentEventType type, String message) {
        AgentSession session = locked(id);
        if (session.getStatus() != RUNNING) return false;
        append(session, type, message);
        return true;
    }

    @Transactional
    public boolean claimRecovery(UUID id, String containerId) {
        AgentSession s = locked(id);
        if (s.getStatus() != RUNNING || s.getRecoveryAttempts() != 0 || s.getIncident() == null) return false;
        s.claimRecoveryAttempt();
        s.getIncident().setStatus(ru.savostov.sre_platform.model.incident.Incident.IncidentStatus.EXECUTING_ACTION);
        append(s, DIAGNOSTIC_STARTED, "Политика разрешила одну попытку docker start. Контейнер: " + containerId);
        return true;
    }

    @Transactional
    public void finishRecovery(UUID id, boolean healthy, String report) {
        AgentSession s = locked(id);
        if (s.getStatus() != RUNNING) return;
        transition(s, healthy ? COMPLETED : FAILED, healthy ? SESSION_COMPLETED : SESSION_FAILED,
                healthy ? "Доступность подтверждена healthcheck" : "Требуется вмешательство",
                report, healthy ? null : "Автоматическое восстановление не подтверждено");
    }

    private ManagedService authorizedService(UUID id) {
        ManagedService service = services.findById(id).orElseThrow(() -> new NoSuchElementException("Сервис не найден"));
        access.require(service.getProject().getId());
        return service;
    }
    private AgentSession authorizedSession(UUID id, boolean lock) {
        AgentSession session = lock ? locked(id) : sessions.findById(id)
                .orElseThrow(() -> new NoSuchElementException("Сессия не найдена"));
        access.require(session.getService().getProject().getId());
        return session;
    }
    private AgentSession locked(UUID id) {
        return sessions.lockById(id).orElseThrow(() -> new NoSuchElementException("Сессия не найдена"));
    }
    private void transition(AgentSession s, AgentSessionStatus status, AgentEventType event, String message, String summary, String error) {
        s.transitionTo(status, summary, error);
        if (s.getIncident() != null && Set.of(COMPLETED, FAILED, CANCELLED).contains(status)) {
            var incident = s.getIncident();
            incident.setStatus(status == COMPLETED
                    ? ru.savostov.sre_platform.model.incident.Incident.IncidentStatus.RESOLVED
                    : ru.savostov.sre_platform.model.incident.Incident.IncidentStatus.ESCALATED);
            incident.setRootCauseSummary(summary != null ? summary : message);
            if (status == COMPLETED) incident.setResolvedAt(java.time.LocalDateTime.now());
        }
        sessions.flush();
        append(s, event, message);
    }
    private void append(AgentSession s, AgentEventType type, String message) {
        events.save(new AgentEvent(s, type, message, events.countByAgentSession_Id(s.getId()) + 1));
    }
    public record StartRequested(UUID sessionId) { }
}

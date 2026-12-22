package ru.savostov.sre_platform.recovery;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;
import lombok.NoArgsConstructor;
import ru.savostov.sre_platform.model.agentSession.AgentSession;
import java.time.Instant;
import java.util.UUID;

/** Durable delivery receipt, including resolved-before-firing tombstones. */
@Entity @Table(name = "recovery_alert")
@Getter @Setter @NoArgsConstructor
public class RecoveryAlert {
    @Id @Column(length = 64) private String id;
    @Column(nullable = false) private UUID serviceId;
    @Column(nullable = false) private Instant startedAt;
    @Column(nullable = false) private boolean resolved;
    @Column(nullable = false) private Instant receivedAt;
    @ManyToOne(fetch = FetchType.LAZY) @JoinColumn(name = "session_id") private AgentSession session;
    @Column(nullable = false, length = 128) private String containerName;
}

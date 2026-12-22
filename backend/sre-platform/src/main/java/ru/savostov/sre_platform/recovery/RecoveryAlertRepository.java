package ru.savostov.sre_platform.recovery;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.*;
public interface RecoveryAlertRepository extends JpaRepository<RecoveryAlert, String> {
    Optional<RecoveryAlert> findFirstByServiceIdOrderByStartedAtDesc(UUID serviceId);
    Optional<RecoveryAlert> findFirstBySession_Id(UUID sessionId);
}

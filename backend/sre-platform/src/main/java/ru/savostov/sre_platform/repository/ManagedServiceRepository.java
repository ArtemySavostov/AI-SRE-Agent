package ru.savostov.sre_platform.repository;

import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.repository.JpaRepository;
import ru.savostov.sre_platform.model.service.ManagedService;

import java.util.List;
import java.util.UUID;

public interface ManagedServiceRepository extends JpaRepository<ManagedService, UUID> {
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select s from ManagedService s where s.id = :id")
    java.util.Optional<ManagedService> lockById(@org.springframework.data.repository.query.Param("id") UUID id);
    List<ManagedService> findByProject_IdAndServer_Id(UUID projectId, UUID serverId, Sort sort);
}

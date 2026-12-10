package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.MemberSession;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface MemberSessionRepository extends JpaRepository<MemberSession, UUID> {

    /** SELECT ... FOR UPDATE. 잠금 순서는 MemberSessionService.refresh 주석을 따른다(세션 → 갱신 토큰). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from MemberSession s where s.id = :id")
    Optional<MemberSession> findByIdForUpdate(UUID id);
}

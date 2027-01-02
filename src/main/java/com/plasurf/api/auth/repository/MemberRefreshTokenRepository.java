package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.MemberRefreshToken;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface MemberRefreshTokenRepository extends JpaRepository<MemberRefreshToken, UUID> {

    /** 잠그기 전에 세션을 찾는 용도라 엔티티를 불러오지 않는다. 불러오면 뒤의 잠금 조회가 영속성 컨텍스트의 옛 상태를 돌려준다. */
    @Query("select t.sessionId from MemberRefreshToken t where t.tokenHash = :tokenHash")
    Optional<UUID> findSessionIdByTokenHash(byte[] tokenHash);

    /** SELECT ... FOR UPDATE. 세션 행을 잠근 뒤에 부른다(MemberSessionService.refresh). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from MemberRefreshToken t where t.tokenHash = :tokenHash")
    Optional<MemberRefreshToken> findByTokenHashForUpdate(byte[] tokenHash);

    /**
     * SELECT ... FOR UPDATE. 세션의 ACTIVE 토큰(uq_refresh_active_session 때문에 많아야 하나). 세션 행을 잠근 뒤에 부른다
     * (MemberSessionService.refresh 잠금 순서). 세션을 잠근 쪽만 토큰을 바꾸므로 잠근 뒤에 읽은 ACTIVE가 그대로 남는다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from MemberRefreshToken t where t.sessionId = :sessionId and t.status = 'ACTIVE'")
    Optional<MemberRefreshToken> findActiveBySessionIdForUpdate(UUID sessionId);

    /** SELECT ... FOR UPDATE. 여러 세션의 ACTIVE 토큰을 id 순서로. 세션 행을 모두 잠근 뒤에 부른다(AccountAccessRevoker). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from MemberRefreshToken t where t.sessionId in :sessionIds and t.status = 'ACTIVE' order by t.id")
    List<MemberRefreshToken> findActiveBySessionIdsForUpdate(Collection<UUID> sessionIds);
}

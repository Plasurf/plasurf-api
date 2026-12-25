package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.MemberSession;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface MemberSessionRepository extends JpaRepository<MemberSession, UUID> {

    /**
     * 세션의 계정 ID만 값으로 읽는다. 잠금 순서가 계정 → 세션이라 세션을 잠그기 전에 계정을 알아야 할 때 쓴다.
     * 주의: 여기서 세션 엔티티를 읽으면 안 된다. 같은 영속성 컨텍스트에서 잠그며 다시 읽어도 처음 읽은 값이 남아,
     * 기다리는 동안 폐기된 세션이 유효해 보인다.
     */
    @Query("select s.accountId from MemberSession s where s.id = :id")
    Optional<UUID> findAccountId(UUID id);

    /** SELECT ... FOR UPDATE. 잠금 순서는 MemberSessionService.refresh 주석을 따른다(세션 → 갱신 토큰). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from MemberSession s where s.id = :id")
    Optional<MemberSession> findByIdForUpdate(UUID id);

    /**
     * SELECT ... FOR UPDATE. 계정의 폐기되지 않은 세션 전부. 만료된 세션도 넣는다: 폐기 시각을 남겨도 잃는 것이 없고 만료를 따로 거르지 않아도 된다.
     * id 순서로 잠근다. 같은 계정의 세션을 여럿 잠그는 다른 경로가 생겨도 같은 순서라 서로 기다리는 고리가 생기지 않는다.
     * 계정 행을 잠근 뒤에 부른다(AccountAccessRevoker).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from MemberSession s where s.accountId = :accountId and s.revokedAt is null order by s.id")
    List<MemberSession> findOpenByAccountIdForUpdate(UUID accountId);
}

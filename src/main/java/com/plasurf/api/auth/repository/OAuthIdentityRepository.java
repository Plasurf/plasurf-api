package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.OAuthIdentity;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface OAuthIdentityRepository extends JpaRepository<OAuthIdentity, UUID> {

    /** 이 외부 식별자가 어느 계정에든 연결돼 있는가 */
    boolean existsByProviderAndProviderSubject(String provider, String providerSubject);

    /** 이 외부 식별자가 연결된 계정 */
    @Query("select i.accountId from OAuthIdentity i where i.provider = :provider and i.providerSubject = :providerSubject")
    Optional<UUID> findAccountId(String provider, String providerSubject);

    /**
     * 연결을 넣는다. 고유 제약에 걸리면 아무것도 바꾸지 않고 0을 돌려준다. 같은 값을 넣는 다른 트랜잭션이 있으면 끝날 때까지 기다린다.
     * 충돌 대상을 적지 않은 이유: (provider, provider_subject)와 (account_id, provider) 둘 다 이렇게 처리해야 한다.
     * 주의: 0이면 기존 행은 새 문장(findAccountId)으로 읽는다. READ COMMITTED라 그사이 커밋된 행이 보인다.
     */
    @Modifying
    @Query(value = "INSERT INTO oauth_identities (id, account_id, provider, provider_subject, linked_at) "
            + "VALUES (uuidv7(), :accountId, :provider, :providerSubject, :linkedAt) ON CONFLICT DO NOTHING", nativeQuery = true)
    int insertIfAbsent(UUID accountId, String provider, String providerSubject, Instant linkedAt);
}

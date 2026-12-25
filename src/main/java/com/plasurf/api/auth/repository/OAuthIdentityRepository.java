package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.OAuthIdentity;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface OAuthIdentityRepository extends JpaRepository<OAuthIdentity, UUID> {

    /** 이 외부 식별자가 어느 계정에든 연결돼 있는가 */
    boolean existsByProviderAndProviderSubject(String provider, String providerSubject);

    /** 이 외부 식별자가 연결된 계정 */
    @Query("select i.accountId from OAuthIdentity i where i.provider = :provider and i.providerSubject = :providerSubject")
    Optional<UUID> findAccountId(String provider, String providerSubject);
}

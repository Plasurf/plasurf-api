package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.OAuthIdentity;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OAuthIdentityRepository extends JpaRepository<OAuthIdentity, UUID> {

    /** 이 외부 식별자가 어느 계정에든 연결돼 있는가 */
    boolean existsByProviderAndProviderSubject(String provider, String providerSubject);
}

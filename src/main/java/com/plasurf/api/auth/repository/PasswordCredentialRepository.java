package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.PasswordCredential;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface PasswordCredentialRepository extends JpaRepository<PasswordCredential, UUID> {

    /** 로그인 검증용. 엔티티는 해시를 꺼내지 못하게 getter가 없어 해시만 조회한다. */
    @Query("select c.passwordHash from PasswordCredential c where c.accountId = :accountId")
    Optional<String> findPasswordHash(UUID accountId);
}

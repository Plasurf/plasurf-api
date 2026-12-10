package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.Account;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface AccountRepository extends JpaRepository<Account, UUID> {

    /** @param email 정규화 이메일(EmailVerification.normalizeEmail). accounts.email은 고유하다. */
    Optional<Account> findByEmail(String email);

    /** 계정 기본 프로필은 활성 프로필 중 is_default 하나다(고유 인덱스 uq_profiles_active_default). 근거: design/data-model.md profiles */
    @Query("select p.id from Profile p where p.accountId = :accountId and p.isDefault = true"
            + " and p.status = com.plasurf.api.profile.entity.ProfileStatus.ACTIVE")
    Optional<UUID> findActiveDefaultProfileId(UUID accountId);
}

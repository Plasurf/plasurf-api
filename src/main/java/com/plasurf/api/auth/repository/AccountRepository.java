package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.Account;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface AccountRepository extends JpaRepository<Account, UUID> {

    /**
     * SELECT ... FOR SHARE. email은 정규화 이메일(EmailVerification.normalizeEmail)이고 accounts.email은 고유하다.
     * 잠그지 않는 findByEmail은 지웠다: 쓰는 곳이 로그인뿐이었고 남겨 두면 잠금 없는 경로로 다시 쓰일 수 있다. 로그인이 비밀번호 해시를 읽기 전에 계정 행을 잠근다(MemberLoginService).
     * FOR SHARE인 이유: 계정을 바꾸는 쓰기의 잠금(MemberLocks.lockAccount의 FOR NO KEY UPDATE)과 부딪혀 비밀번호 재설정과 한 줄로 서고,
     *   같은 계정의 로그인끼리는 서로 막지 않는다.
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("select a from Account a where a.email = :email")
    Optional<Account> findByEmailForShare(String email);

    /** 계정 기본 프로필은 활성 프로필 중 is_default 하나다(고유 인덱스 uq_profiles_active_default). 근거: design/data-model.md profiles */
    @Query("select p.id from Profile p where p.accountId = :accountId and p.isDefault = true"
            + " and p.status = com.plasurf.api.profile.entity.ProfileStatus.ACTIVE")
    Optional<UUID> findActiveDefaultProfileId(UUID accountId);
}

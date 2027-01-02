package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.Account;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface AccountRepository extends JpaRepository<Account, UUID> {

    /**
     * SELECT ... FOR KEY SHARE. email은 정규화 이메일(EmailVerification.normalizeEmail)이고 accounts.email은 고유하다.
     * 잠그지 않는 findByEmail은 지웠다: 쓰는 곳이 로그인뿐이었고 남겨 두면 잠금 없는 경로로 다시 쓰일 수 있다. 로그인이 비밀번호 해시를 읽기 전에 계정 행을 잠근다(MemberLoginService).
     * FOR KEY SHARE인 이유: 로그인을 막아야 하는 쓰기의 잠금(MemberLocks.lockAccountAgainstLogin의 FOR UPDATE)과만 부딪힌다.
     *   FOR SHARE로 올리면 게시글 작성과 프로필 삭제 같은 쓰기(lockAccount의 FOR NO KEY UPDATE)까지 기다리고, 기다리는 로그인이 서버의 로그인 자리를
     *   모두 채워 다른 계정의 로그인도 429가 된다(이슈 #92). 같은 계정의 로그인끼리는 서로 막지 않는다.
     * 네이티브 쿼리인 이유: JPA의 LockModeType에는 KEY SHARE가 없다.
     */
    @Query(value = "SELECT * FROM accounts WHERE email = :email FOR KEY SHARE", nativeQuery = true)
    Optional<Account> findByEmailForKeyShare(String email);

    /**
     * SELECT ... FOR KEY SHARE. 소셜 로그인은 연결(oauth_identities)에서 계정 ID를 알아 ID로 잠근다.
     * 잠금 수준과 네이티브 쿼리인 이유는 findByEmailForKeyShare와 같다. 시각과 상태는 이 잠금을 얻은 뒤에 본다.
     */
    @Query(value = "SELECT * FROM accounts WHERE id = :id FOR KEY SHARE", nativeQuery = true)
    Optional<Account> findByIdForKeyShare(UUID id);

    /** 계정 기본 프로필은 활성 프로필 중 is_default 하나다(고유 인덱스 uq_profiles_active_default). 근거: design/data-model.md profiles */
    @Query("select p.id from Profile p where p.accountId = :accountId and p.isDefault = true"
            + " and p.status = com.plasurf.api.profile.entity.ProfileStatus.ACTIVE")
    Optional<UUID> findActiveDefaultProfileId(UUID accountId);
}

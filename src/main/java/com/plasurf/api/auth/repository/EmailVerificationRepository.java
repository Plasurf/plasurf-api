package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.EmailVerification;
import jakarta.persistence.LockModeType;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface EmailVerificationRepository extends JpaRepository<EmailVerification, UUID> {

    /**
     * 가입 발송 한도에 드는 발송 시각(오름차순). 구간 안에 접수된 건과, 결과를 아직 기록하지 않은 PENDING을 센다.
     * 이유: PENDING을 빼면 동시에 들어온 요청이 모두 한도 확인을 통과한 뒤 함께 접수된다.
     *       PENDING은 시한(send_deadline_at)이 지나도 결과 기록 전이면 센다. 시한은 등록 시각부터 재지만 발송은 커밋 뒤에 시작하고
     *       결과 기록은 더 늦어서, 시한으로 끊으면 그 틈에 들어온 요청이 한도를 넘긴다(PR #20 리뷰).
     *       상한: 시한이 집계 구간(10분)보다 오래 지난 PENDING은 결과 기록 전에 프로세스가 멈춘 건으로 보고 세지 않는다.
     *       발송 시각은 시한으로 보므로 Retry-After도 그때 풀린다.
     * 근거: design/authentication.md "이메일 확인과 발송" 1, 2. 인덱스 idx_email_verifications_signup (purpose, email, accepted_at)
     */
    @Query("""
            select coalesce(v.acceptedAt, v.sendDeadlineAt) from EmailVerification v
            where v.purpose = 'SIGNUP' and v.email = :email
              and (v.acceptedAt > :windowStart
                   or (v.sendStatus = com.plasurf.api.auth.entity.SendStatus.PENDING and v.sendDeadlineAt > :windowStart))
            order by coalesce(v.acceptedAt, v.sendDeadlineAt)
            """)
    List<Instant> findSignupSendTimes(String email, Instant windowStart);

    /**
     * 프로필 삭제 발송 한도에 드는 발송 시각(오름차순). 세는 기준은 findSignupSendTimes와 같고 범위만 다르다.
     * 이 계정의 모든 프로필을 합산한다. 삭제된 프로필을 빼면 삭제한 만큼 한도가 다시 열린다.
     * 전제조건: 계정 행을 잠갔다. 잠그지 않으면 동시에 들어온 요청이 같은 수를 본다.
     * 근거: design/data-model.md email_verifications(같은 계정이 소유한 모든 프로필 ID, 삭제된 프로필 포함),
     *       policies/product-policy.md "이메일 본인 확인". 인덱스 idx_email_verifications_target (purpose, target_id, accepted_at)
     */
    @Query("""
            select coalesce(v.acceptedAt, v.sendDeadlineAt) from EmailVerification v
            where v.purpose = 'PROFILE_DELETE' and v.targetId in (select p.id from Profile p where p.accountId = :accountId)
              and (v.acceptedAt > :windowStart
                   or (v.sendStatus = com.plasurf.api.auth.entity.SendStatus.PENDING and v.sendDeadlineAt > :windowStart))
            order by coalesce(v.acceptedAt, v.sendDeadlineAt)
            """)
    List<Instant> findProfileDeletionSendTimes(UUID accountId, Instant windowStart);

    /**
     * 탈퇴 예약 발송 한도에 드는 발송 시각(오름차순). 세는 기준과 전제조건은 findProfileDeletionSendTimes와 같고 범위만 이 계정의 탈퇴 코드다.
     * 근거: policies/product-policy.md "이메일 본인 확인". 인덱스 idx_email_verifications_target (purpose, target_id, accepted_at)
     */
    @Query("""
            select coalesce(v.acceptedAt, v.sendDeadlineAt) from EmailVerification v
            where v.purpose = 'WITHDRAWAL_REQUEST' and v.targetId = :accountId
              and (v.acceptedAt > :windowStart
                   or (v.sendStatus = com.plasurf.api.auth.entity.SendStatus.PENDING and v.sendDeadlineAt > :windowStart))
            order by coalesce(v.acceptedAt, v.sendDeadlineAt)
            """)
    List<Instant> findWithdrawalSendTimes(UUID accountId, Instant windowStart);

    /**
     * 정규화 이메일 단위의 트랜잭션 advisory lock. 트랜잭션이 끝나면 풀린다.
     * 근거: design/authentication.md "이메일 확인과 발송" 2 (잠글 계정 행이 없는 가입에서는 advisory lock)
     * 값을 돌려주는 이유: pg_advisory_xact_lock은 void라 JPA 네이티브 쿼리가 받을 결과 행을 만들어야 한다.
     */
    @Query(value = "SELECT 1 FROM pg_advisory_xact_lock(:key)", nativeQuery = true)
    Integer lockSignupEmail(long key);

    /**
     * 이 가입 세션에서 활성화된 뒤 무효화되지 않은 코드. 활성화를 세션 행 잠금 안에서만 하므로 많아야 하나다.
     * 확인한 행도 돌려준다. 그래서 새 코드를 활성화하면 이전 확인 결과도 함께 무효화된다.
     * 근거: plasurf-docs design/api/authentication.md "가입 인증 코드 확인" 처리 조건(새 코드가 활성화되면 이메일이 같아도 새 확인).
     */
    @Query("""
            select v from EmailVerification v
            where v.purpose = 'SIGNUP' and v.targetId = :signupSessionId
              and v.issuedAt is not null and v.invalidatedAt is null
            """)
    List<EmailVerification> findIssuedForSignup(UUID signupSessionId);

    /**
     * 이 프로필과 시작 세션에서 활성화된 뒤 무효화되지 않은 코드. 활성화를 계정 행 잠금 안에서만 하므로 많아야 하나다.
     * 다른 세션의 코드는 넣지 않는다. 그래서 다른 기기에서 새 코드를 받아도 입력 중인 코드는 원래 만료 시각까지 쓸 수 있다.
     * 근거: policies/product-policy.md "이메일 본인 확인" (프로필 삭제 인증을 묶는 범위는 대상 프로필과 요청을 시작한 로그인 세션,
     *       재발급은 같은 용도와 인증 범위의 이전 코드를 폐기)
     */
    @Query("""
            select v from EmailVerification v
            where v.purpose = 'PROFILE_DELETE' and v.targetId = :profileId and v.sessionId = :sessionId
              and v.issuedAt is not null and v.invalidatedAt is null
            """)
    List<EmailVerification> findIssuedForProfileDeletion(UUID profileId, UUID sessionId);

    /** 이 계정과 시작 세션에서 활성화된 뒤 무효화되지 않은 탈퇴 코드. 다른 세션의 코드를 넣지 않는 이유는 findIssuedForProfileDeletion과 같다. */
    @Query("""
            select v from EmailVerification v
            where v.purpose = 'WITHDRAWAL_REQUEST' and v.targetId = :accountId and v.sessionId = :sessionId
              and v.issuedAt is not null and v.invalidatedAt is null
            """)
    List<EmailVerification> findIssuedForWithdrawal(UUID accountId, UUID sessionId);

    /** 이 계정에서 활성화된 뒤 무효화되지 않은 재설정 링크. 활성화를 계정 행 잠금 안에서만 하므로 많아야 하나다. */
    @Query("""
            select v from EmailVerification v
            where v.purpose = 'PASSWORD_RESET' and v.targetId = :accountId
              and v.issuedAt is not null and v.invalidatedAt is null
            """)
    List<EmailVerification> findIssuedForPasswordReset(UUID accountId);

    /**
     * 이 가입 세션의 코드 행만 FOR UPDATE로 잠근다.
     * 이유: 잠그지 않으면 동시에 들어온 틀린 값이 모두 같은 failed_attempts를 읽고 400을 받아 10회 한도를 넘는다.
     *   세션 조건을 쿼리에 넣어, 409로 거절할 다른 세션의 코드 행에는 잠금을 걸지 않는다(PR #25 리뷰).
     *   다른 세션의 코드는 없는 코드와 같게 다룬다. 근거: design/authentication.md "이메일 확인과 발송"(사용 시 대상과 시작 세션 확인).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from EmailVerification v where v.id = :id and v.purpose = 'SIGNUP' and v.targetId = :signupSessionId")
    Optional<EmailVerification> lockForSignup(UUID id, UUID signupSessionId);

    /** 이 프로필과 시작 세션의 코드 행만 FOR UPDATE로 잠근다. 다른 프로필이나 세션의 코드는 없는 코드와 같다(lockForSignup과 같은 이유). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from EmailVerification v where v.id = :id and v.purpose = 'PROFILE_DELETE' and v.targetId = :profileId and v.sessionId = :sessionId")
    Optional<EmailVerification> lockForProfileDeletion(UUID id, UUID profileId, UUID sessionId);

    /** 이 계정과 시작 세션의 탈퇴 코드 행만 FOR UPDATE로 잠근다. 다른 용도, 계정, 세션의 코드는 없는 코드와 같다(lockForSignup과 같은 이유). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from EmailVerification v where v.id = :id and v.purpose = 'WITHDRAWAL_REQUEST' and v.targetId = :accountId "
            + "and v.sessionId = :sessionId")
    Optional<EmailVerification> lockForWithdrawal(UUID id, UUID accountId, UUID sessionId);

    /**
     * 비밀번호 재설정 링크의 대상 계정 ID와 검증값. 계정 행을 먼저 잠그려고 링크 행을 잠그기 전에 읽는다(잠금 순서 계정 → 링크).
     * 엔티티를 불러오지 않는 이유: 불러오면 뒤의 잠금 조회가 영속성 컨텍스트의 옛 상태를 돌려준다(MemberRefreshTokenRepository.findSessionIdByTokenHash와 같다).
     * 두 컬럼은 발급 뒤 바뀌지 않아(updatable = false) 잠그지 않고 읽어도 된다.
     */
    @Query("""
            select v.targetId as accountId, v.secretDigest as secretDigest from EmailVerification v
            where v.id = :id and v.purpose = 'PASSWORD_RESET' and v.targetType = 'ACCOUNT'
            """)
    Optional<PasswordResetTarget> findPasswordResetTarget(UUID id);

    /** 잠그기 전에 읽는 재설정 링크의 대상과 검증값 */
    interface PasswordResetTarget {

        UUID getAccountId();

        byte[] getSecretDigest();

        /** EmailVerification.matches와 같이 걸린 시간으로 값을 추측할 수 없게 비교한다. */
        default boolean matches(byte[] submittedDigest) {
            return MessageDigest.isEqual(getSecretDigest(), submittedDigest);
        }
    }

    /** 이 계정의 비밀번호 재설정 링크 행만 FOR UPDATE로 잠근다. 계정 행을 잠근 뒤에 부른다(PasswordResetService.reset). */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from EmailVerification v where v.id = :id and v.purpose = 'PASSWORD_RESET' and v.targetId = :accountId")
    Optional<EmailVerification> lockForPasswordReset(UUID id, UUID accountId);

    /**
     * 정규화 이메일로 등록된 계정이 있는가. accounts는 계정 엔티티 없이 읽기만 한다.
     * lower(email)로 비교하는 이유: 고유 인덱스 uq_accounts_email이 lower(email)이라 이 인덱스를 쓰고, 고유 판정과 같은 기준이 된다.
     *   저장값은 정규화(소문자)라 email = :email과 결과가 같다. 탈퇴(WITHDRAWN)는 email이 비어 걸리지 않는다.
     * 근거: design/authentication.md "회원 가입과 동의" (코드가 일치하면 정규화한 이메일이 계정에 이미 등록돼 있는지 확인한다)
     */
    @Query(value = "SELECT EXISTS (SELECT 1 FROM accounts WHERE lower(email) = :email)", nativeQuery = true)
    boolean existsAccountWithEmail(String email);
}

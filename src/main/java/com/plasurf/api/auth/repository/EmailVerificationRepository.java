package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.EmailVerification;
import jakarta.persistence.LockModeType;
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
     * 정규화 이메일 단위의 트랜잭션 advisory lock. 트랜잭션이 끝나면 풀린다.
     * 근거: design/authentication.md "이메일 확인과 발송" 2 (잠글 계정 행이 없는 가입에서는 advisory lock)
     * 값을 돌려주는 이유: pg_advisory_xact_lock은 void라 JPA 네이티브 쿼리가 받을 결과 행을 만들어야 한다.
     */
    @Query(value = "SELECT 1 FROM pg_advisory_xact_lock(:key)", nativeQuery = true)
    Integer lockSignupEmail(long key);

    /** 이 가입 세션에서 활성화된 뒤 무효화되지 않은 코드. 활성화를 세션 행 잠금 안에서만 하므로 많아야 하나다. */
    @Query("""
            select v from EmailVerification v
            where v.purpose = 'SIGNUP' and v.targetId = :signupSessionId
              and v.issuedAt is not null and v.invalidatedAt is null
            """)
    List<EmailVerification> findIssuedForSignup(UUID signupSessionId);

    default Optional<EmailVerification> findAwaitingForSignup(UUID signupSessionId, Instant now) {
        return findIssuedForSignup(signupSessionId).stream()
                .filter(verification -> verification.isAwaitingVerificationAt(now))
                .findFirst();
    }

    /**
     * 가입에 쓸 수 있는 확인 결과. findIssuedForSignup은 확인한 행도 돌려주므로 새 코드를 활성화하면 이 결과도 무효화된다.
     * 직접 정함(2026-12-10, C4 작업 지시): 같은 이메일이어도 새 코드를 요청했다면 새 확인을 받는다. 단순하고 안전하다.
     */
    default Optional<EmailVerification> findVerifiedForSignup(UUID signupSessionId) {
        return findIssuedForSignup(signupSessionId).stream()
                .filter(EmailVerification::hasUsableVerification)
                .findFirst();
    }

    /**
     * 코드 확인 동안 행을 FOR UPDATE로 잠근다.
     * 이유: 잠그지 않으면 동시에 들어온 틀린 값이 모두 같은 failed_attempts를 읽고 400을 받아 10회 한도를 넘는다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from EmailVerification v where v.id = :id")
    Optional<EmailVerification> lockById(UUID id);

    /**
     * 정규화 이메일로 등록된 계정이 있는가. accounts는 계정 엔티티 없이 읽기만 한다.
     * lower(email)로 비교하는 이유: 고유 인덱스 uq_accounts_email이 lower(email)이라 이 인덱스를 쓰고, 고유 판정과 같은 기준이 된다.
     *   저장값은 정규화(소문자)라 email = :email과 결과가 같다. 탈퇴(WITHDRAWN)는 email이 비어 걸리지 않는다.
     * 근거: design/authentication.md "회원 가입과 동의" (코드가 일치하면 정규화한 이메일이 계정에 이미 등록돼 있는지 확인한다)
     */
    @Query(value = "SELECT EXISTS (SELECT 1 FROM accounts WHERE lower(email) = :email)", nativeQuery = true)
    boolean existsAccountWithEmail(String email);
}

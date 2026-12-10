package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.EmailVerification;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface EmailVerificationRepository extends JpaRepository<EmailVerification, UUID> {

    /**
     * 가입 발송 한도에 드는 발송 시각(오름차순). 구간 안에 접수된 건과, 아직 시한이 지나지 않은 PENDING을 센다.
     * 이유: PENDING을 빼면 동시에 들어온 요청이 모두 한도 확인을 통과한 뒤 함께 접수된다.
     *       시한이 지난 PENDING은 결과 기록 전에 프로세스가 멈춘 건이라 세지 않는다.
     * 근거: design/authentication.md "이메일 확인과 발송" 1, 2. 인덱스 idx_email_verifications_signup (purpose, email, accepted_at)
     */
    @Query("""
            select coalesce(v.acceptedAt, v.sendDeadlineAt) from EmailVerification v
            where v.purpose = 'SIGNUP' and v.email = :email
              and (v.acceptedAt > :windowStart
                   or (v.sendStatus = com.plasurf.api.auth.entity.SendStatus.PENDING and v.sendDeadlineAt > :now))
            order by coalesce(v.acceptedAt, v.sendDeadlineAt)
            """)
    List<Instant> findSignupSendTimes(String email, Instant windowStart, Instant now);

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
}

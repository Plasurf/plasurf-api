package com.plasurf.api.auth.entity;

import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.infra.mail.EmailSendResult;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Generated;

/**
 * 이메일 인증 코드 하나의 발송과 활성 상태. 가입(SIGNUP), 프로필 삭제(PROFILE_DELETE), 탈퇴 예약(WITHDRAWAL_REQUEST) 용도를 만든다.
 * 회원 비밀번호 재설정(PASSWORD_RESET)은 코드가 아니라 링크다. 유효기간이 다르다.
 *
 * 근거: plasurf-docs design/data-model.md email_verifications, design/authentication.md "이메일 확인과 발송"
 * consumed_at은 최종 동작(가입 완료, 프로필 삭제, 탈퇴 예약)이 쓴다.
 * 시각은 PostgreSQL timestamptz가 저장하는 마이크로초까지만 쓴다(SignupSession과 같은 이유).
 */
@Entity
@Table(name = "email_verifications")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class EmailVerification {

    /** 근거: design/authentication.md "이메일 확인과 발송" 5 (숫자 코드는 활성화 시각부터 10분) */
    public static final Duration CODE_LIFETIME = Duration.ofMinutes(10);
    /** 근거: design/authentication.md "비밀번호 설정과 재설정" (활성화한 시점부터 30분) */
    public static final Duration LINK_LIFETIME = Duration.ofMinutes(30);
    /** 근거: design/authentication.md "이메일 확인과 발송" 1 (직전 10분의 accepted_at을 집계해 최대 5건) */
    public static final int SEND_LIMIT = 5;
    public static final Duration SEND_WINDOW = Duration.ofMinutes(10);
    /** 근거: design/api/authentication.md "코드와 링크의 사용 범위" (최대 10회 입력할 수 있다) */
    public static final int MAX_ATTEMPTS = 10;

    private static final String SIGNUP = "SIGNUP";
    private static final String PROFILE_DELETE = "PROFILE_DELETE";
    private static final String PASSWORD_RESET = "PASSWORD_RESET";
    private static final String WITHDRAWAL_REQUEST = "WITHDRAWAL_REQUEST";
    private static final String ACCOUNT = "ACCOUNT";

    /**
     * 앱이 아니라 DB가 INSERT 때 만든다. 이 값의 크기가 요청 순서다(isRequestedAfter).
     * 이유: 앱 서버가 만들면 서버마다 시계가 달라, 먼저 요청을 받은 서버의 시계가 빠를 때 순서가 뒤집힌다(#21).
     */
    @Id
    @Generated(sql = "uuidv7()")
    private UUID id;

    @Column(nullable = false, updatable = false)
    private String purpose;

    @Column(nullable = false, updatable = false)
    private String targetType;

    @Column(nullable = false, updatable = false)
    private UUID targetId;

    @Column(nullable = false, updatable = false)
    private String email;

    /** 인증을 시작한 로그인 세션. 로그인 전인 가입에서는 비운다. */
    @Column(updatable = false)
    private UUID sessionId;

    @Column(nullable = false, updatable = false)
    private byte[] secretDigest;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private SendStatus sendStatus;

    @Column(nullable = false, updatable = false)
    private Instant sendDeadlineAt;

    private Instant acceptedAt;

    @Column(nullable = false)
    private int failedAttempts;

    private Instant issuedAt;

    private Instant expiresAt;

    @Column(insertable = false)
    private Instant verifiedAt;

    @Column(insertable = false)
    private Instant consumedAt;

    private Instant invalidatedAt;

    private EmailVerification(String purpose, String targetType, UUID targetId, UUID sessionId, String email, byte[] secretDigest,
            Instant sendDeadlineAt) {
        this.purpose = purpose;
        this.targetType = targetType;
        this.targetId = targetId;
        this.sessionId = sessionId;
        this.email = email;
        this.secretDigest = secretDigest;
        this.sendStatus = SendStatus.PENDING;
        this.sendDeadlineAt = sendDeadlineAt.truncatedTo(ChronoUnit.MICROS);
    }

    /** 발송 전 기록. email은 normalizeEmail을 거친 값이다. */
    public static EmailVerification pendingForSignup(UUID signupSessionId, String email, byte[] secretDigest, Instant sendDeadlineAt) {
        return new EmailVerification(SIGNUP, "SIGNUP_SESSION", signupSessionId, null, email, secretDigest, sendDeadlineAt);
    }

    /**
     * 발송 전 기록. 삭제할 프로필과 인증을 시작한 로그인 세션에 묶는다.
     * 근거: policies/product-policy.md "이메일 본인 확인" (인증을 묶는 범위), design/data-model.md email_verifications
     *
     * @param email 계정의 등록 이메일
     */
    public static EmailVerification pendingForProfileDeletion(UUID profileId, UUID sessionId, String email, byte[] secretDigest,
            Instant sendDeadlineAt) {
        return new EmailVerification(PROFILE_DELETE, "PROFILE", profileId, sessionId, email, secretDigest, sendDeadlineAt);
    }

    /**
     * 발송 전 기록. 탈퇴할 계정과 인증을 시작한 로그인 세션에 묶는다. 근거는 pendingForProfileDeletion과 같다.
     *
     * @param email 계정의 등록 이메일
     */
    public static EmailVerification pendingForWithdrawal(UUID accountId, UUID sessionId, String email, byte[] secretDigest,
            Instant sendDeadlineAt) {
        return new EmailVerification(WITHDRAWAL_REQUEST, ACCOUNT, accountId, sessionId, email, secretDigest, sendDeadlineAt);
    }

    /**
     * 발송 전 기록. 계정과 발급 당시 등록 이메일에 묶는다. 링크를 여는 브라우저에 세션을 요구하지 않아 sessionId는 비운다.
     *
     * @param email 계정의 등록 이메일
     */
    public static EmailVerification pendingForPasswordReset(UUID accountId, String email, byte[] secretDigest, Instant sendDeadlineAt) {
        return new EmailVerification(PASSWORD_RESET, ACCOUNT, accountId, null, email, secretDigest, sendDeadlineAt);
    }

    /**
     * 가입 발송 집계와 저장에 쓰는 이메일. 앞뒤 공백을 지우고 전부 소문자로 바꾼다.
     * 근거: plasurf-docs design/authentication.md "이메일 확인과 발송"(정규화 이메일 정의).
     * 언어 설정에 따라 결과가 달라지지 않게 Locale.ROOT로 바꾼다.
     */
    public static String normalizeEmail(String raw) {
        return raw == null ? null : raw.strip().toLowerCase(Locale.ROOT);
    }

    /**
     * 발송 한도에 걸렸으면 다시 보낼 수 있을 때까지 남은 시간.
     *
     * @param sendTimes 집계 구간 안의 발송 시각. 접수된 건은 accepted_at, 결과 기록 전인 PENDING은 send_deadline_at. 오름차순.
     */
    public static Optional<Duration> retryAfter(List<Instant> sendTimes, Instant now) {
        if (sendTimes.size() < SEND_LIMIT) {
            return Optional.empty();
        }
        // 이 시각이 구간 밖으로 나가면 남은 건이 한도보다 하나 적어진다.
        Instant freedAt = sendTimes.get(sendTimes.size() - SEND_LIMIT).plus(SEND_WINDOW);
        return Optional.of(Duration.between(now, freedAt));
    }

    public void recordSendResult(EmailSendResult result, Instant now) {
        switch (result) {
            case ACCEPTED -> {
                sendStatus = SendStatus.ACCEPTED;
                acceptedAt = now.truncatedTo(ChronoUnit.MICROS);
            }
            case FAILED -> sendStatus = SendStatus.FAILED;
            case UNCONFIRMED -> sendStatus = SendStatus.UNKNOWN;
        }
    }

    /** 근거: design/authentication.md "이메일 확인과 발송" 5 (접수가 확인되고 발급·만료 시각이 있는 코드만 검증한다) */
    public void activate(Instant now) {
        issue(now);
        expiresAt = issuedAt.plus(CODE_LIFETIME);
    }

    private void issue(Instant now) {
        if (sendStatus != SendStatus.ACCEPTED) {
            throw new IllegalStateException("접수되지 않은 코드는 활성화할 수 없다: id=" + id);
        }
        issuedAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * 같은 인증 범위의 이전 코드를 무효화하고 이 코드를 활성화한다. 더 나중에 요청된 코드가 이미 활성이면 아무것도 바꾸지 않는다.
     * 값을 돌려주는 이유: 활성화하지 않았으면 부르는 쪽이 발송을 확인하지 못한 것과 같은 503으로 답한다.
     * 근거: design/authentication.md "이메일 확인과 발송" 4
     *
     * @param issued 같은 인증 범위에서 활성화된 뒤 무효화되지 않은 코드. 범위를 잠근 뒤에 읽은 것이어야 한다
     * @return 활성화했으면 true
     */
    public boolean activateReplacing(List<EmailVerification> issued, Instant now) {
        if (!supersede(issued, now)) {
            return false;
        }
        activate(now);
        return true;
    }

    /**
     * activateReplacing의 재설정 링크판. 만료는 30분 뒤이고, 탈퇴 예약 계정은 복구 마감이 이르면 그 시각이다.
     *
     * @param account 이 링크의 대상 계정. 잠근 뒤에 읽어 재설정을 받는 상태인지 확인한 것이어야 한다
     * @return 활성화했으면 true
     */
    public boolean activatePasswordResetReplacing(List<EmailVerification> issued, Account account, Instant now) {
        if (!supersede(issued, now)) {
            return false;
        }
        issue(now);
        expiresAt = account.capAtRecoveryDeadline(issuedAt.plus(LINK_LIFETIME));
        return true;
    }

    /** 더 나중에 요청된 것이 이미 발급돼 있으면 false. 아니면 이전 것을 모두 무효화한다. */
    private boolean supersede(List<EmailVerification> issued, Instant now) {
        if (issued.stream().anyMatch(other -> other.isRequestedAfter(this))) {
            return false;
        }
        issued.forEach(other -> other.invalidate(now));
        return true;
    }

    public void invalidate(Instant now) {
        invalidatedAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * 이 행이 other보다 나중에 요청됐는가. id가 UUIDv7이라 앞부분이 생성 시각이고, DB 시계 하나로 만들어 앱 서버가 여럿이어도 비교할 수 있다(#21).
     * 이유: 늦게 도착한 발송 결과가 더 최근 요청의 활성 코드를 덮어쓰지 않게 한다(design/authentication.md "이메일 확인과 발송" 4).
     * 주의: DB 시계가 뒤로 가면(예: DB가 다른 서버로 넘어갈 때) 뒤로 간 시간이 지날 때까지 순서가 뒤집히고,
     *       그동안 같은 범위의 새 요청은 503이다. 그 뒤에 다시 요청하면 풀린다.
     */
    public boolean isRequestedAfter(EmailVerification other) {
        return id.compareTo(other.id) > 0;
    }

    /** 확인을 기다리는 활성 코드인가. 만료 시각과 같거나 입력 횟수를 다 썼으면 이미 아니다. */
    public boolean isAwaitingVerificationAt(Instant now) {
        return issuedAt != null && invalidatedAt == null && verifiedAt == null && consumedAt == null && now.isBefore(expiresAt)
                && failedAttempts < MAX_ATTEMPTS;
    }


    /**
     * 이 계정의 비밀번호 재설정에 지금 쓸 수 있는 링크인가. 사전 확인과 제출이 같은 판단을 쓴다. 다이제스트 비교(matches)는 따로 한다.
     * 활성화(issued_at)됐고, 무효화와 소비 전이고, 발급 당시 이메일이 지금 등록 이메일이고, 계정이 재설정을 받는 상태여야 한다.
     * 시각에 걸린 판단(계정의 복구 마감, 링크 만료)은 맨 뒤에 둔다. 만료 정각부터는 쓸 수 없다.
     * verified_at은 보지 않는다: 사전 확인은 쓰지 않고(문서), 제출은 소비와 함께 쓰므로 소비 전에 채워진 행이 없다.
     * failed_attempts도 보지 않는다: 문서에 링크 입력 횟수 제한이 없다.
     * 근거: design/api/authentication.md "회원 비밀번호 설정 링크 사전 확인", "새 비밀번호 설정", design/authentication.md "비밀번호 설정과 재설정"
     *
     * @param account 이 링크의 대상 계정. 제출에서는 잠근 뒤에 읽은 것이어야 한다
     */
    public boolean isUsablePasswordResetLinkFor(Account account, Instant now) {
        return PASSWORD_RESET.equals(purpose) && ACCOUNT.equals(targetType) && targetId.equals(account.getId())
                && issuedAt != null && invalidatedAt == null && consumedAt == null
                && account.isRegisteredEmail(email)
                && account.acceptsPasswordResetAt(now) && now.isBefore(expiresAt);
    }

    /** 제출한 코드의 다이제스트와 비교한다. 이유: 일반 equals는 앞에서부터 다른 바이트에서 멈춰 걸린 시간으로 값을 추측할 수 있다. */
    public boolean matches(byte[] submittedDigest) {
        return MessageDigest.isEqual(secretDigest, submittedDigest);
    }

    /**
     * 제출한 코드를 확인한다. 틀린 값이면 실패 횟수를 늘린다. 값을 돌려주는 이유: 거절해도 늘린 횟수는 커밋해야 해서 예외로 알리지 않는다.
     * 근거: design/api/README.md "이메일 코드 오류". 10번째로 틀리면 더 입력할 수 없으므로 400 대신 409로 새 코드를 요청하게 한다.
     *
     * @return 거절 이유. 맞으면 빈 값
     */
    public Optional<ErrorCode> submit(byte[] submittedDigest, Instant now) {
        if (!isAwaitingVerificationAt(now)) {
            return Optional.of(ErrorCode.EMAIL_CHALLENGE_UNAVAILABLE);
        }
        if (matches(submittedDigest)) {
            return Optional.empty();
        }
        recordFailedAttempt();
        return Optional.of(isAwaitingVerificationAt(now) ? ErrorCode.EMAIL_CODE_INVALID : ErrorCode.EMAIL_CHALLENGE_UNAVAILABLE);
    }

    public void recordFailedAttempt() {
        failedAttempts++;
    }

    public void markVerified(Instant now) {
        verifiedAt = now.truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * 가입에 쓸 수 있는 확인 결과인가. 코드 만료 시각은 보지 않는다. 가입 세션의 유효 여부는 부르는 쪽이 확인한다.
     * 근거: design/authentication.md "회원 가입과 동의" (코드 만료 후에도 가입 세션이 유효하고 등록할 주소가 같으면 그 결과로 가입을 마칠 수 있다)
     */
    public boolean hasUsableVerification() {
        return verifiedAt != null && invalidatedAt == null && consumedAt == null;
    }

    /** 최종 동작(가입 완료, 프로필 삭제, 탈퇴 예약)과 같은 트랜잭션에서 부른다. 근거: design/authentication.md "이메일 확인과 발송" 5 */
    public void consume(Instant now) {
        consumedAt = now.truncatedTo(ChronoUnit.MICROS);
    }
}

package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.IssuedLogin;
import com.plasurf.api.auth.dto.StartedSignupSession;
import com.plasurf.api.auth.entity.Account;
import com.plasurf.api.auth.entity.MemberSession;
import com.plasurf.api.auth.repository.AccountRepository;
import com.plasurf.api.auth.repository.MemberOAuthRequestRepository;
import com.plasurf.api.auth.repository.OAuthIdentityRepository;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.common.token.WithdrawalRecoveryTokens;
import com.plasurf.api.infra.metrics.MemberMetrics;
import com.plasurf.api.infra.metrics.MemberMetrics.OAuthStage;
import com.plasurf.api.infra.oauth.OAuthClient;
import com.plasurf.api.infra.oauth.OAuthIdentification;
import com.plasurf.api.infra.oauth.OAuthProvider;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 소셜 인증 콜백. 판정은 위에서부터 처음 맞는 것이다. 근거: plasurf-docs design/api/authentication.md "소셜 인증 결과 처리",
 * "콜백 처리 규칙", design/authentication.md "소셜 로그인과 연동", "탈퇴 복구 인증"
 *
 * 순서: 인증 시도 소비(짧은 트랜잭션, 커밋) → 트랜잭션 없이 공급자 호출 → 새 트랜잭션에서 용도에 따라 로그인 또는 연결 처리.
 *   공급자를 기다리는 동안 DB 연결을 쥐면 느린 공급자가 연결 풀을 비워 다른 API까지 멈춘다.
 *   소비를 먼저 커밋하는 이유: 뒤 단계가 실패해도 같은 state를 다시 쓸 수 없다.
 * 어떤 실패도 예외로 내보내지 않는다. 브라우저가 직접 여는 주소라 JSON 오류 대신 결과 화면으로 보낸다.
 * 로그인 실패 집계(login_throttles)는 건드리지 않는다. 비밀번호 시도가 아니다.
 * 주의: 로그에는 공급자, 용도, 단계, 실패 종류만 남긴다. 예외 메시지에는 쿼리 값이 섞일 수 있어 남기지 않는다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OAuthCallbackService {

    private static final String STOPPED = "OAuth 콜백을 끝내지 못했다: provider={} purpose={} stage={} kind={}";

    private final OAuthClients clients;
    private final OAuthStartService startService;
    private final MemberOAuthRequestRepository requestRepository;
    private final OAuthIdentityRepository identityRepository;
    private final AccountRepository accountRepository;
    private final MemberSessionService memberSessionService;
    private final MemberSessionGuard memberSessionGuard;
    private final SignupSessionService signupSessionService;
    private final WithdrawalRecoveryTokens withdrawalRecoveryTokens;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final MemberMetrics metrics;

    /** 결과 화면의 result 값. 근거: openapi member/authentication.yaml OAuthResult */
    public enum Result {
        SIGNED_IN("signedIn"),
        SIGNUP_REQUIRED("signupRequired"),
        LINKED("linked"),
        LINK_CONFLICT("linkConflict"),
        WITHDRAWAL_PENDING("withdrawalPending"),
        ACCOUNT_UNAVAILABLE("accountUnavailable"),
        CANCELLED("cancelled"),
        RESTART_REQUIRED("restartRequired"),
        PROVIDER_UNAVAILABLE("providerUnavailable"),
        FAILED("failed");

        private final String value;

        Result(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }
    }

    /**
     * @param consumed 인증 시도를 소비했는가. 소비했을 때만 브라우저 확인용 쿠키를 지운다
     * @param returnPath signedIn, signupRequired, linked에만 있다
     * @param token 결과에 따라 갱신, 가입, 복구 쿠키에 담을 원문. 없으면 null
     * @param tokenExpiresAt token의 만료 시각
     */
    public record Outcome(Result result, boolean consumed, String returnPath, String token, Instant tokenExpiresAt) {

        static Outcome unconsumed(Result result) {
            return new Outcome(result, false, null, null, null);
        }

        static Outcome of(Result result) {
            return new Outcome(result, true, null, null, null);
        }

        @Override
        public String toString() {
            return "Outcome[result=" + result + ", consumed=" + consumed + "]";
        }
    }

    /**
     * @param states state 쿼리의 모든 값. 없으면 null(errors, codes도 같다)
     * @param browserToken 확인용 쿠키 값. 없으면 null
     */
    public Outcome complete(OAuthProvider provider, String[] states, String browserToken, String[] errors, String[] codes) {
        String state = single(states);
        if (state == null || state.isEmpty() || browserToken == null || browserToken.isEmpty()) {
            return Outcome.unconsumed(Result.RESTART_REQUIRED);
        }
        Optional<MemberOAuthRequestRepository.Consumed> consumed;
        try {
            consumed = transactionTemplate.execute(status -> requestRepository.consume(
                    RandomToken.hashOf(state), provider.code(), RandomToken.hashOf(browserToken), clock.instant()));
        } catch (DataAccessException | TransactionException e) {
            log.error(OAuthStartService.DATABASE_FAILURE, provider.code(), "unknown", "consume", e.getClass().getSimpleName());
            metrics.oauthInterrupted(OAuthStage.CALLBACK);
            return Outcome.unconsumed(Result.FAILED);
        } catch (RuntimeException e) {
            unexpected(provider, "unknown", "consume", e);
            return Outcome.unconsumed(Result.FAILED);
        }
        if (consumed.isEmpty()) {
            return Outcome.unconsumed(Result.RESTART_REQUIRED);
        }
        return afterConsume(provider, consumed.get(), state, errors, codes);
    }

    private Outcome afterConsume(OAuthProvider provider, MemberOAuthRequestRepository.Consumed request, String state,
            String[] errors, String[] codes) {
        String purpose = request.purpose().name();
        String stage = "provider";
        try {
            if (errors != null) {
                return Outcome.of(ofProviderError(single(errors)));
            }
            String code = single(codes);
            if (code == null || code.isEmpty()) {
                return Outcome.of(Result.FAILED);
            }
            OAuthClient client = clients.find(provider)
                    .orElseThrow(() -> new IllegalStateException("설정되지 않은 공급자의 콜백"));
            OAuthIdentification identification = client.identify(new OAuthClient.CodeExchange(
                    code, state, startService.redirectUri(provider), request.pkceVerifier(), request.nonceHash()));
            stage = switch (request.purpose()) {
                case SIGN_IN -> "signIn";
                case LINK -> "link";
            };
            return switch (identification) {
                case OAuthIdentification.Identified identified -> transactionTemplate.execute(status -> switch (request.purpose()) {
                    case SIGN_IN -> signIn(provider, identified.subject(), request.returnPath());
                    case LINK -> link(provider, identified.subject(), request, status);
                });
                case OAuthIdentification.Unavailable unavailable -> {
                    log.warn(STOPPED, provider.code(), purpose, "provider", "unavailable");
                    yield Outcome.of(Result.PROVIDER_UNAVAILABLE);
                }
                case OAuthIdentification.Rejected rejected -> {
                    log.warn(STOPPED, provider.code(), purpose, "provider", "rejected");
                    yield Outcome.of(Result.FAILED);
                }
            };
        } catch (DataAccessException | TransactionException e) {
            log.error(OAuthStartService.DATABASE_FAILURE, provider.code(), purpose, stage, e.getClass().getSimpleName());
            metrics.oauthInterrupted(OAuthStage.CALLBACK);
            return Outcome.of(Result.FAILED);
        } catch (RuntimeException e) {
            unexpected(provider, purpose, stage, e);
            return Outcome.of(Result.FAILED);
        }
    }

    /** error를 여러 번 보내면 값이 없는 것(null)으로 와서 그 밖의 error다. */
    private static Result ofProviderError(String error) {
        return switch (error == null ? "" : error) {
            case "access_denied" -> Result.CANCELLED;
            case "temporarily_unavailable", "server_error" -> Result.PROVIDER_UNAVAILABLE;
            default -> Result.FAILED;
        };
    }

    /**
     * 계정 행을 FOR KEY SHARE로 잠근 뒤 시각과 상태를 읽는다. 비밀번호 로그인과 같은 이유다(MemberLoginService, #92):
     * 잠그지 않으면 비밀번호 재설정이 세션을 폐기하는 사이에 만든 세션이 살아남는다.
     */
    private Outcome signIn(OAuthProvider provider, String subject, String returnPath) {
        Optional<UUID> accountId = identityRepository.findAccountId(provider.code(), subject);
        if (accountId.isEmpty()) {
            StartedSignupSession signup = signupSessionService.startSocial(provider.code(), subject);
            return new Outcome(Result.SIGNUP_REQUIRED, true, returnPath, signup.token(), signup.expiresAt());
        }
        Account account = accountRepository.findByIdForKeyShare(accountId.get())
                .orElseThrow(() -> new IllegalStateException("연결된 계정이 없다: accountId=" + accountId.get()));
        Instant now = clock.instant();
        if (account.isActive()) {
            UUID profileId = accountRepository.findActiveDefaultProfileId(account.getId())
                    .orElseThrow(() -> new IllegalStateException("활성 계정에 활성 기본 프로필이 없다: accountId=" + account.getId()));
            IssuedLogin login = memberSessionService.open(account.getId(), profileId, account.getAuthVersion(), now);
            return new Outcome(Result.SIGNED_IN, true, returnPath, login.refreshToken(), login.refreshExpiresAt());
        }
        if (account.isRecoverableAt(now)) {
            WithdrawalRecoveryTokens.Issued token =
                    withdrawalRecoveryTokens.issue(account.getId(), account.getAuthVersion(), now, account.getPurgeAfter());
            return new Outcome(Result.WITHDRAWAL_PENDING, true, null, token.value(), token.expiresAt());
        }
        return Outcome.of(Result.ACCOUNT_UNAVAILABLE);
    }

    /**
     * 시작한 계정과 세션이 아직 유효할 때만 연결을 저장한다. 회원 세션, 갱신 토큰, 로그인 쿠키는 바꾸지 않는다.
     * 순서: 계정 행, 세션 행 잠금 → INSERT → 세션과 계정 확인 → 판정.
     * 주의: 확인은 기다릴 수 있는 문장이 모두 끝난 뒤에 한다. INSERT는 같은 식별자를 넣는 다른 트랜잭션을 기다려서, 먼저 확인하면
     * 그사이 만료된 세션에 연결된다. 쓸 수 없으면 넣은 행까지 되돌린다.
     */
    private Outcome link(OAuthProvider provider, String subject, MemberOAuthRequestRepository.Consumed request,
            TransactionStatus status) {
        Optional<MemberSession> session = memberSessionGuard.lockById(request.memberSessionId());
        if (session.isEmpty()) {
            return Outcome.of(Result.RESTART_REQUIRED);
        }
        UUID accountId = session.get().getAccountId();
        boolean inserted = identityRepository.insertIfAbsent(
                accountId, provider.code(), subject, clock.instant().truncatedTo(ChronoUnit.MICROS)) == 1;
        if (!memberSessionGuard.isStillUsable(session.get())) {
            status.setRollbackOnly();
            return Outcome.of(Result.RESTART_REQUIRED);
        }
        // 못 넣었으면 이 식별자가 이 계정 것일 때만 같은 연결이다. 그 밖에는 남의 식별자이거나 같은 공급자의 다른 소셜 계정이다.
        if (inserted || identityRepository.findAccountId(provider.code(), subject).filter(accountId::equals).isPresent()) {
            return new Outcome(Result.LINKED, true, request.returnPath(), null, null);
        }
        return Outcome.of(Result.LINK_CONFLICT);
    }

    /** 예상하지 못한 예외는 종류와 던진 위치만 남긴다. */
    private static void unexpected(OAuthProvider provider, String purpose, String stage, RuntimeException e) {
        StackTraceElement[] trace = e.getStackTrace();
        log.error(STOPPED + " at={}", provider.code(), purpose, stage, e.getClass().getSimpleName(),
                trace.length == 0 ? "unknown" : trace[0]);
    }

    /** 없거나 여러 번 왔으면 null */
    private static String single(String[] values) {
        return values == null || values.length != 1 ? null : values[0];
    }
}

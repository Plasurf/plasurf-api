package com.plasurf.api.auth.service;

import com.plasurf.api.auth.entity.OAuthPurpose;
import com.plasurf.api.auth.repository.MemberOAuthRequestRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.infra.metrics.MemberMetrics;
import com.plasurf.api.infra.metrics.MemberMetrics.OAuthStage;
import com.plasurf.api.infra.oauth.OAuthClient;
import com.plasurf.api.infra.oauth.OAuthProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** 소셜 로그인과 계정 연결 시작. 근거: plasurf-docs design/authentication.md "소셜 로그인과 연동" 1 */
@Slf4j
@Service
@EnableConfigurationProperties(OAuthAddresses.class)
@RequiredArgsConstructor
public class OAuthStartService {

    /** 인증 시도의 유효기간. 브라우저 확인용 쿠키의 Max-Age도 같다(같은 절). */
    public static final Duration LIFETIME = Duration.ofMinutes(10);

    /** DB 오류로 멈춘 OAuth 요청의 로그 문구. 횟수는 지표 plasurf.oauth.interruptions가 센다(plasurf-docs infrastructure/operations.md). */
    static final String DATABASE_FAILURE = "DB 오류로 OAuth 요청을 중단했다: provider={} purpose={} stage={} cause={}";

    private final OAuthClients clients;
    private final OAuthAddresses addresses;
    private final MemberOAuthRequestRepository requestRepository;
    private final MemberSessionGuard memberSessionGuard;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final MemberMetrics metrics;

    /**
     * @param authorizationUrl 브라우저가 열 공급자 인증 URL
     * @param browserToken 확인용 쿠키에 담을 원문. DB에는 해시만 있다
     */
    public record Started(String authorizationUrl, String browserToken) {

        @Override
        public String toString() {
            return "Started[<hidden>]";
        }
    }

    /**
     * @param returnPath 검증을 마친 내부 경로. 없으면 null
     * @throws ApiException 503 OAUTH_START_UNAVAILABLE: 설정되지 않은 공급자이거나 시도를 저장하지 못했다
     */
    public Started start(OAuthProvider provider, String returnPath) {
        return issue(provider, OAuthPurpose.SIGN_IN, returnPath, () -> null);
    }

    /**
     * 로그인한 회원의 계정 연결 시작. 저장하는 트랜잭션에서 계정과 세션을 잠그고 다시 확인한 뒤 세션 ID를 적는다.
     *
     * @throws ApiException start의 503, 그리고 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE
     */
    public Started startLink(OAuthProvider provider, String returnPath, MemberPrincipal member) {
        return issue(provider, OAuthPurpose.LINK, returnPath, () -> {
            memberSessionGuard.lock(member);
            return member.sessionId();
        });
    }

    /** @param memberSessionId 저장 트랜잭션 안에서 부른다. 로그인용은 null을 준다 */
    private Started issue(OAuthProvider provider, OAuthPurpose purpose, String returnPath, Supplier<UUID> memberSessionId) {
        OAuthClient client = clients.find(provider).orElseThrow(() -> new ApiException(ErrorCode.OAUTH_START_UNAVAILABLE));
        RandomToken state = RandomToken.generate();
        RandomToken browser = RandomToken.generate();
        String verifier = client.usesPkce() ? RandomToken.generate().value() : null;
        RandomToken nonce = client.usesNonce() ? RandomToken.generate() : null;
        String url = client.authorizationUrl(new OAuthClient.AuthorizationParameters(state.value(), redirectUri(provider),
                verifier == null ? null : challengeOf(verifier), nonce == null ? null : nonce.value()));
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        try {
            transactionTemplate.executeWithoutResult(status -> requestRepository.insert(state.hash(), provider.code(), purpose,
                    memberSessionId.get(), browser.hash(), returnPath, verifier, nonce == null ? null : nonce.hash(), now,
                    now.plus(LIFETIME)));
        } catch (DataAccessException | TransactionException e) {
            // 연결을 얻지 못하면 TransactionException이다. 메시지는 남기지 않고 종류만 남긴다.
            log.error(DATABASE_FAILURE, provider.code(), purpose.name(), "start", e.getClass().getSimpleName());
            metrics.oauthInterrupted(OAuthStage.START);
            throw new ApiException(ErrorCode.OAUTH_START_UNAVAILABLE);
        }
        return new Started(url, browser.value());
    }

    /** 콜백 요청과 코드 교환에 같은 값을 써야 한다. */
    String redirectUri(OAuthProvider provider) {
        return addresses.callbackBaseUrl() + ApiPaths.V1 + "/auth/oauth/" + provider.code() + "/callback";
    }

    /** RFC 7636 S256 */
    private static String challengeOf(String verifier) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(RandomToken.hashOf(verifier));
    }
}

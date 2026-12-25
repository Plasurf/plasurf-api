package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.OAuthStartRequest;
import com.plasurf.api.auth.dto.OAuthStartResponse;
import com.plasurf.api.auth.entity.SignupSession;
import com.plasurf.api.auth.service.OAuthAddresses;
import com.plasurf.api.auth.service.OAuthCallbackService;
import com.plasurf.api.auth.service.OAuthStartService;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.json.JsonBody;
import com.plasurf.api.common.web.AllowedOrigins;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.infra.oauth.OAuthProvider;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.BiFunction;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriUtils;
import tools.jackson.databind.json.JsonMapper;

/** 근거: plasurf-docs design/api/openapi/member/authentication.yaml startOAuthLogin, startOAuthLink, completeOAuthFlow */
@RestController
@RequestMapping(ApiPaths.V1 + "/auth/oauth/{provider}")
@RequiredArgsConstructor
public class OAuthController {

    private final OAuthStartService startService;
    private final OAuthCallbackService callbackService;
    private final OAuthAddresses addresses;
    private final AllowedOrigins allowedOrigins;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    /**
     * 검사 순서: provider 400 → 본문 형식 400(JSON이 아닌 Content-Type은 415) → Origin 403 → returnPath 400 → 공급자 설정 503 → 저장 503.
     * 본문은 없어도 된다.
     */
    @PostMapping("/login")
    ResponseEntity<OAuthStartResponse> login(
            @PathVariable String provider,
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            @RequestHeader(name = HttpHeaders.CONTENT_TYPE, required = false) String contentType,
            @RequestBody(required = false) byte[] body) throws HttpMediaTypeNotSupportedException {
        return start(provider, origin, contentType, body, startService::start);
    }

    /**
     * 로그인한 회원만 쓴다. MemberPrincipal 인자가 먼저 풀려 인증 401, 409가 다른 검사보다 앞선다. 그 뒤 순서는 login과 같고,
     * 저장할 때 세션을 잠그고 다시 확인해 401, 409가 날 수 있다.
     */
    @PostMapping("/link")
    ResponseEntity<OAuthStartResponse> link(
            MemberPrincipal member,
            @PathVariable String provider,
            @RequestHeader(name = HttpHeaders.ORIGIN, required = false) String origin,
            @RequestHeader(name = HttpHeaders.CONTENT_TYPE, required = false) String contentType,
            @RequestBody(required = false) byte[] body) throws HttpMediaTypeNotSupportedException {
        return start(provider, origin, contentType, body,
                (target, returnPath) -> startService.startLink(target, returnPath, member));
    }

    private ResponseEntity<OAuthStartResponse> start(String provider, String origin, String contentType, byte[] body,
            BiFunction<OAuthProvider, String, OAuthStartService.Started> starter) throws HttpMediaTypeNotSupportedException {
        OAuthProvider target = providerOf(provider);
        OAuthStartRequest request = OAuthStartRequest.parse(jsonMapper, JsonBody.absent(body, contentType) ? null : body);
        allowedOrigins.verify(origin);
        OAuthStartService.Started started = starter.apply(target, request.validatedReturnPath());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.SET_COOKIE,
                        MemberCookies.of(MemberCookies.OAUTH_NAME, started.browserToken(), OAuthStartService.LIFETIME).toString())
                .body(new OAuthStartResponse(started.authorizationUrl()));
    }

    /**
     * 공급자가 브라우저를 돌려보내는 주소라 Origin을 보지 않는다. state와 시작 브라우저 쿠키로 확인한다.
     * 쿼리를 원문 값 목록으로 읽는 이유: 여러 번 보낸 값을 구분해야 한다(QueryParams). 여기서는 400이 아니라 결과로 답한다.
     * 확인용 쿠키는 소비했을 때만 지운다. 실패 때 지우면 다른 창에서 진행 중인 인증이 끊긴다.
     */
    @GetMapping("/callback")
    ResponseEntity<Void> callback(
            @PathVariable String provider,
            @CookieValue(name = MemberCookies.OAUTH_NAME, required = false) String browserToken,
            HttpServletRequest request) {
        OAuthProvider target = providerOf(provider);
        OAuthCallbackService.Outcome outcome = callbackService.complete(target, request.getParameterValues("state"), browserToken,
                request.getParameterValues("error"), request.getParameterValues("code"));
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.SEE_OTHER)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.LOCATION, location(target, outcome));
        if (outcome.consumed()) {
            response.header(HttpHeaders.SET_COOKIE, MemberCookies.of(MemberCookies.OAUTH_NAME, "", Duration.ZERO).toString());
        }
        switch (outcome.result()) {
            case SIGNED_IN -> response.header(HttpHeaders.SET_COOKIE,
                    MemberCookies.of(MemberCookies.REFRESH_NAME, outcome.token(), remainingUntil(outcome.tokenExpiresAt())).toString());
            case SIGNUP_REQUIRED -> response.header(HttpHeaders.SET_COOKIE,
                    MemberCookies.of(SignupSessionController.COOKIE_NAME, outcome.token(), SignupSession.LIFETIME).toString());
            case WITHDRAWAL_PENDING -> response.header(HttpHeaders.SET_COOKIE,
                    MemberCookies.recovery(outcome.token(), remainingUntil(outcome.tokenExpiresAt())).toString());
            default -> {
            }
        }
        return response.build();
    }

    private static OAuthProvider providerOf(String code) {
        return OAuthProvider.fromCode(code).orElseThrow(() -> new ApiException(ErrorCode.VALIDATION_FAILED));
    }

    private String location(OAuthProvider provider, OAuthCallbackService.Outcome outcome) {
        String location = addresses.webBaseUrl() + "/auth/oauth/result?provider=" + provider.code()
                + "&result=" + outcome.result().value();
        // 예약 문자를 모두 인코딩해 경로 안의 &, #이 다른 쿼리 값이 되지 않게 한다.
        return outcome.returnPath() == null ? location
                : location + "&returnPath=" + UriUtils.encode(outcome.returnPath(), StandardCharsets.UTF_8);
    }

    /** 음수면 ResponseCookie가 Max-Age를 빼므로 0으로 둔다(MemberSessionController.refresh). */
    private Duration remainingUntil(Instant expiresAt) {
        Duration remaining = Duration.between(clock.instant(), expiresAt);
        return remaining.isNegative() ? Duration.ZERO : remaining;
    }
}

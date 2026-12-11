package com.plasurf.api.common.web;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.token.AccessTokenVerifier;
import com.plasurf.api.common.token.AccessTokenVerifier.VerifiedAccessToken;
import java.time.Clock;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

/**
 * 컨트롤러 메서드 인자가 MemberPrincipal이면 Bearer Access JWT를 검증하고 계정과 프로필을 확인해 넘긴다.
 *
 * 인자 해석기로 고른 이유:
 * - 회원 경로 표시가 곧 인자다. 인자를 받지 않는 메서드는 회원 정보를 쓸 수 없어서, 경로 목록과 컨트롤러가 어긋날 일이 없다.
 * - 컨트롤러 호출 단계에서 던진 ApiException이 GlobalExceptionHandler로 가서 401, 409에도 Cache-Control과 X-Request-Id가 그대로 붙는다.
 *   서블릿 필터로 하면 그 처리를 따로 맞춰야 한다.
 * 계정과 프로필은 auth, profile 엔티티 대신 이 클래스의 SQL로 읽는다. profile, post 같은 패키지도 이 해석기를 쓰므로 common이
 * 도메인을 알면 순환이 생긴다(ArchitectureTest).
 */
@Component
@RequiredArgsConstructor
public class MemberPrincipalResolver implements HandlerMethodArgumentResolver {

    private static final String BEARER = "Bearer ";
    /** 프로필은 계정과 따로 LEFT JOIN한다. 프로필이 없거나 남의 것이어도 계정 행은 나와야 계정 오류를 먼저 낼 수 있다. */
    private static final String STATE_SQL = "SELECT a.status, a.auth_version, p.account_id, p.status "
            + "FROM accounts a LEFT JOIN profiles p ON p.id = ? WHERE a.id = ?";

    private final AccessTokenVerifier verifier;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    @Override
    public boolean supportsParameter(MethodParameter parameter) {
        return parameter.getParameterType() == MemberPrincipal.class;
    }

    /** 인증 방식 이름은 대소문자를 가리지 않는다(RFC 7235 2.1). 계정이 없으면 AUTHENTICATION_REQUIRED(plasurf-docs PR #4). */
    @Override
    public MemberPrincipal resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
            NativeWebRequest request, WebDataBinderFactory binderFactory) {
        return resolve(request.getHeader(HttpHeaders.AUTHORIZATION));
    }

    /**
     * Authorization 헤더 값으로 같은 확인을 한다. 인자로 받을 수 없는 경로가 직접 부른다:
     * 로그아웃은 갱신 쿠키가 없을 때만 Access JWT를 보므로(design/api/authentication.md "로그아웃"), 인자로 받으면 쿠키 요청도 JWT 검증에 걸린다.
     *
     * @param header 없으면 null
     */
    public MemberPrincipal resolve(String header) {
        if (header == null || !header.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
            throw new ApiException(ErrorCode.AUTHENTICATION_REQUIRED);
        }
        VerifiedAccessToken token = verifier.verify(header.substring(BEARER.length()), clock.instant());
        return state(token.accountId(), token.profileId()).toPrincipal(token);
    }

    /**
     * 요청 처음에 확인한 계정과 프로필을 같은 규칙으로 다시 확인한다. 잠금을 기다리는 사이 탈퇴 처리나 프로필 삭제가 끝났을 수 있는 쓰기가,
     * 잠금을 얻은 뒤 쓰기 전에 부른다. 오류는 요청 처음과 같다(계정 401 SESSION_UNAVAILABLE, 프로필 409 PROFILE_UNAVAILABLE, 계정 없음 401).
     * 부르는 쪽 트랜잭션 안에서 읽는다. READ COMMITTED에서 이 문장은 잠금을 얻기 전에 커밋된 변경을 본다.
     */
    public void recheck(MemberPrincipal principal) {
        state(principal.accountId(), principal.profileId()).requireUsable(principal.accountId(), principal.authVersion());
    }

    private MemberState state(UUID accountId, UUID profileId) {
        return jdbc.query(STATE_SQL, (rs, row) -> new MemberState(rs.getString(1), rs.getLong(2), rs.getObject(3, UUID.class), rs.getString(4)),
                        profileId, accountId)
                .stream()
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.AUTHENTICATION_REQUIRED));
    }
}

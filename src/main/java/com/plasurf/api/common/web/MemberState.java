package com.plasurf.api.common.web;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.token.AccessTokenVerifier.VerifiedAccessToken;
import java.util.UUID;

/**
 * Access JWT 요청 때 읽은 계정과 토큰 프로필의 현재 상태. 프로필 행이 없으면 프로필 값은 null이다.
 *
 * 근거: plasurf-docs design/authentication.md "회원 세션과 갱신" 요청별 확인 표(일반 Access JWT 요청. 계정 상태 조건은 plasurf-docs PR #4),
 *       design/api/authentication.md "세션 사용 규칙", design/api/README.md "세션 오류와 재시도"
 * 세션 폐기 상태는 보지 않는다(문서: 매 요청 조회하지 않음). 로그아웃한 세션의 토큰도 만료(최대 5분)까지 쓸 수 있다.
 */
record MemberState(String accountStatus, long authVersion, UUID profileAccountId, String profileStatus) {

    /**
     * 계정을 먼저 본다. 쓸 수 없는 계정이면 프로필 상태를 알려 줄 이유가 없다.
     * 다른 계정 프로필은 삭제됐어도 401이다. 409를 주면 남의 프로필이 삭제됐는지 드러난다.
     */
    MemberPrincipal toPrincipal(VerifiedAccessToken token) {
        requireUsable(token.accountId(), token.authVersion());
        return new MemberPrincipal(token.accountId(), token.sessionId(), token.profileId(), token.authVersion());
    }

    /** 토큰의 계정과 인증 버전으로 판정한다. 요청 처음과 잠근 뒤 다시 확인할 때(MemberPrincipalResolver.recheck) 같은 규칙을 쓴다. */
    void requireUsable(UUID tokenAccountId, long tokenAuthVersion) {
        if (!"ACTIVE".equals(accountStatus) || authVersion != tokenAuthVersion) {
            throw new ApiException(ErrorCode.SESSION_UNAVAILABLE);
        }
        if (!tokenAccountId.equals(profileAccountId)) {
            throw new ApiException(ErrorCode.AUTHENTICATION_REQUIRED);
        }
        if (!"ACTIVE".equals(profileStatus)) {
            throw new ApiException(ErrorCode.PROFILE_UNAVAILABLE);
        }
    }
}

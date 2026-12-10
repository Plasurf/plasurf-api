package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.IssuedLogin;
import com.plasurf.api.auth.entity.MemberRefreshToken;
import com.plasurf.api.auth.entity.MemberSession;
import com.plasurf.api.auth.repository.MemberRefreshTokenRepository;
import com.plasurf.api.auth.repository.MemberSessionRepository;
import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.common.token.RandomToken;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 회원 세션을 열고 첫 갱신 토큰과 Access JWT를 발급한다. 지금은 가입 완료만 부른다. 로그인과 탈퇴 철회도 같은 발급을 쓴다.
 * 근거: plasurf-docs design/authentication.md "회원 세션과 갱신", design/data-model.md member_sessions, member_refresh_tokens
 */
@Service
@RequiredArgsConstructor
public class MemberSessionService {

    private final MemberSessionRepository memberSessionRepository;
    private final MemberRefreshTokenRepository memberRefreshTokenRepository;
    private final AccessTokenIssuer accessTokenIssuer;

    /**
     * MANDATORY: 세션과 갱신 토큰은 부르는 쪽의 변경(가입이면 계정 생성)과 함께 커밋해야 한다. 근거: design/api/authentication.md "가입 완료 조건"
     * 값을 돌려주는 이유: 토큰 원문은 DB에 없어서 여기서 돌려주지 않으면 응답과 쿠키에 실을 방법이 없다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public IssuedLogin open(UUID accountId, UUID profileId, long authVersion, Instant now) {
        MemberSession session = memberSessionRepository.save(MemberSession.open(accountId, now));
        RandomToken refresh = RandomToken.generate();
        memberRefreshTokenRepository.save(MemberRefreshToken.issue(session.getId(), refresh.hash(), now, session.expiresAt()));
        AccessTokenIssuer.AccessToken access =
                accessTokenIssuer.issue(accountId, session.getId(), profileId, authVersion, now, session.expiresAt());
        return new IssuedLogin(access.value(), access.expiresAt(), refresh.value(), session.expiresAt());
    }
}

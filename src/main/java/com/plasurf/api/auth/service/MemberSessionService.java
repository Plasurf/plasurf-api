package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.AccessSessionResponse;
import com.plasurf.api.auth.dto.IssuedLogin;
import com.plasurf.api.auth.dto.RefreshedSession;
import com.plasurf.api.auth.entity.Account;
import com.plasurf.api.auth.entity.MemberRefreshToken;
import com.plasurf.api.auth.entity.MemberSession;
import com.plasurf.api.auth.repository.AccountRepository;
import com.plasurf.api.auth.repository.MemberRefreshTokenRepository;
import com.plasurf.api.auth.repository.MemberSessionRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.profile.entity.Profile;
import com.plasurf.api.profile.entity.ProfileStatus;
import com.plasurf.api.profile.repository.ProfileRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 회원 세션을 열고(open) 갱신 토큰을 회전하며(refresh) Access JWT를 발급한다. open은 지금 가입 완료만 부른다.
 * 로그인과 탈퇴 철회도 같은 발급을 쓴다. 근거: plasurf-docs design/authentication.md "회원 세션과 갱신", design/data-model.md member_sessions, member_refresh_tokens
 */
@Service
@RequiredArgsConstructor
public class MemberSessionService {

    private final MemberSessionRepository memberSessionRepository;
    private final MemberRefreshTokenRepository memberRefreshTokenRepository;
    private final AccountRepository accountRepository;
    private final ProfileRepository profileRepository;
    private final AccessTokenIssuer accessTokenIssuer;
    private final Clock clock;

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

    /**
     * 갱신 쿠키로 새 Access JWT를 발급하고 갱신 토큰을 회전한다. 근거: design/api/authentication.md "액세스 토큰 갱신", "세션 사용 규칙"
     *
     * 잠금 순서: 토큰 해시로 세션 ID만 찾는다(잠금 없음) → member_sessions 행 FOR UPDATE → member_refresh_tokens 행 FOR UPDATE.
     *   로그아웃, 비밀번호 재설정, 탈퇴 예약처럼 세션과 갱신 토큰을 함께 바꾸는 경로도 이 순서를 지킨다. 순서가 다르면 서로 기다리다 교착된다.
     *   같은 쿠키로 두 요청이 오면 뒤 요청은 세션 잠금에서 기다렸다가 앞 요청이 커밋한 USED를 읽고 401로 끝난다.
     * 시각은 두 잠금을 얻은 직후에 읽는다. 앞 요청을 기다리는 동안 세션이나 토큰이 만료될 수 있어서, 요청을 받은 시각으로 판단하면
     *   만료된 세션으로 회전하게 된다(PR #34 리뷰). 이 시각으로 만료 판단, 소비, 연장, 발급을 한다.
     * 상태는 잠근 뒤에 다시 본다: 토큰, 세션, 계정 순. 계정은 잠그지 않고 세션을 잠근 같은 트랜잭션에서 읽는다(PR #32 답글:
     *   쓰기 경로는 상태를 바꾸는 트랜잭션 안에서 다시 확인). 계정 상태를 바꾸는 쪽이 세션을 폐기할 때 이 세션 잠금을 기다린다.
     * 오류 순서: 세션과 토큰, 계정(401) → 프로필(404, 409). 프로필을 확인한 뒤에만 기존 토큰을 소비한다.
     * 소비된 토큰이 다시 와도 401만 주고 세션은 폐기하지 않는다(plasurf-docs PR #5: 여러 탭 경합과 끊긴 응답은 정상 상황).
     *
     * @param requestedProfileId 생략(null)이면 활성 기본 프로필
     */
    @Transactional
    public RefreshedSession refresh(String refreshToken, UUID requestedProfileId) {
        if (refreshToken == null || refreshToken.isEmpty()) {
            throw sessionUnavailable();
        }
        byte[] tokenHash = RandomToken.hashOf(refreshToken);
        UUID sessionId = memberRefreshTokenRepository.findSessionIdByTokenHash(tokenHash).orElseThrow(MemberSessionService::sessionUnavailable);
        MemberSession session = memberSessionRepository.findByIdForUpdate(sessionId).orElseThrow(MemberSessionService::sessionUnavailable);
        MemberRefreshToken current = memberRefreshTokenRepository.findByTokenHashForUpdate(tokenHash)
                .orElseThrow(MemberSessionService::sessionUnavailable);
        Instant now = clock.instant();
        if (!current.isUsableAt(now) || !session.isUsableAt(now)) {
            throw sessionUnavailable();
        }
        Account account = accountRepository.findById(session.getAccountId()).filter(Account::isActive)
                .orElseThrow(MemberSessionService::sessionUnavailable);
        UUID profileId = chooseProfile(account.getId(), requestedProfileId);

        current.consume(now);
        session.extend(now);
        // USED를 먼저 DB에 반영한다. Hibernate는 한 번의 flush에서 INSERT를 UPDATE보다 먼저 보내서,
        // 그대로 두면 후속 ACTIVE 토큰이 기존 ACTIVE 토큰과 함께 있게 되어 uq_refresh_active_session에 걸린다.
        memberRefreshTokenRepository.flush();
        RandomToken next = RandomToken.generate();
        MemberRefreshToken successor = memberRefreshTokenRepository.save(
                MemberRefreshToken.issue(sessionId, next.hash(), now, session.expiresAt()));
        current.linkSuccessor(successor.getId());
        AccessTokenIssuer.AccessToken access =
                accessTokenIssuer.issue(account.getId(), sessionId, profileId, account.getAuthVersion(), now, session.expiresAt());
        return new RefreshedSession(profileId, new IssuedLogin(access.value(), access.expiresAt(), next.value(), session.expiresAt()));
    }

    /**
     * 갱신 쿠키로 찾은 세션을 로그아웃한다. 근거: design/api/authentication.md "로그아웃" (plasurf-docs PR #7)
     *
     * 잠금 순서와 시각은 refresh와 같다: 토큰 해시로 세션 ID(잠금 없음) → 세션 FOR UPDATE → 토큰 FOR UPDATE, 그 직후 시각.
     *   같은 쿠키로 갱신이 먼저 커밋되면 이 토큰은 USED라 401이다. 브라우저는 새 쿠키로 다시 로그아웃한다.
     * 토큰이 ACTIVE가 아니거나 만료, 세션이 폐기나 만료면 401 SESSION_UNAVAILABLE이고 아무것도 바꾸지 않는다.
     *   쿠키 제거는 컨트롤러가 한다(문서: 이 응답에도 쿠키 제거).
     * 계정 상태는 보지 않는다. 문서의 로그아웃 처리 조건에 없고, 쓸 수 없는 계정의 세션을 닫아도 잃는 것이 없다.
     */
    @Transactional
    public void logout(String refreshToken) {
        if (refreshToken == null || refreshToken.isEmpty()) {
            throw sessionUnavailable();
        }
        byte[] tokenHash = RandomToken.hashOf(refreshToken);
        UUID sessionId = memberRefreshTokenRepository.findSessionIdByTokenHash(tokenHash).orElseThrow(MemberSessionService::sessionUnavailable);
        MemberSession session = memberSessionRepository.findByIdForUpdate(sessionId).orElseThrow(MemberSessionService::sessionUnavailable);
        MemberRefreshToken current = memberRefreshTokenRepository.findByTokenHashForUpdate(tokenHash)
                .orElseThrow(MemberSessionService::sessionUnavailable);
        Instant now = clock.instant();
        if (!current.isUsableAt(now) || !session.isUsableAt(now)) {
            throw sessionUnavailable();
        }
        revoke(session, now);
    }

    /**
     * Access JWT의 sid 세션을 로그아웃한다. 토큰, 계정, 프로필 확인은 MemberPrincipalResolver가 먼저 했다.
     * 이미 폐기나 만료된 세션은 바꾸지 않고 끝낸다(문서: 204). 로그아웃 뒤에도 그 JWT는 만료(최대 5분)까지 유효하므로
     *   같은 JWT로 다시 와도 성공이어야 한다. 세션 행이 없을 때도 같이 끝낸다: 서명한 sid라 계정 파기 말고는 없어지지 않는다.
     * 근거: design/api/authentication.md "로그아웃" (plasurf-docs PR #7)
     */
    @Transactional
    public void logoutSession(UUID sessionId) {
        memberSessionRepository.findByIdForUpdate(sessionId).ifPresent(session -> {
            Instant now = clock.instant();
            if (session.isUsableAt(now)) {
                revoke(session, now);
            }
        });
    }

    /** 세션을 잠근 뒤에 부른다. 세션의 ACTIVE 토큰을 잠가 함께 폐기한다(잠금 순서 세션 → 토큰). */
    private void revoke(MemberSession session, Instant now) {
        session.revokeByLogout(now);
        memberRefreshTokenRepository.findActiveBySessionIdForUpdate(session.getId()).ifPresent(token -> token.revoke(now));
    }

    /**
     * 현재 탭의 행위 프로필을 바꿔 그 프로필의 Access JWT를 발급한다. 근거: design/api/authentication.md "현재 탭의 프로필 전환"(plasurf-docs 611036d),
     * "세션 사용 규칙"
     *
     * 세션은 읽기만 하고 잠그지 않는다: 전환은 세션 유휴 만료, last_seen_at, 갱신 토큰을 바꾸지 않는다(문서). 바꾸는 것이 없으니
     *   로그아웃과 동시에 와도 지킬 순서가 없다. 로그아웃 직전에 읽어 발급한 토큰은 로그아웃 뒤 남는 다른 Access JWT와 같이 만료(최대 5분)까지 쓸 수 있다.
     * 오류 순서는 갱신과 같다: 세션, 계정(401) → 프로필(404, 409). 계정은 해석기(MemberPrincipalResolver)가 이미 봤지만
     *   발급에 쓸 현재 auth_version을 이 트랜잭션에서 읽으면서 상태도 다시 본다.
     * 만료는 갱신과 같이 지금 + 5분과 세션 만료 중 이른 시각이다(AccessTokenIssuer). 세션을 늘리지 않으므로 세션 만료가 가까우면 그만큼 짧다.
     * 값을 돌려주는 이유: JWT는 저장하지 않아 여기서 돌려주지 않으면 응답에 실을 방법이 없다(조회 메서드는 MyAccountService.find처럼 응답 DTO를 돌려준다).
     *
     * @param sessionId 요청 Access JWT의 sid
     * @param tokenAuthVersion 요청 Access JWT의 auth_version(해석기가 확인한 값)
     */
    @Transactional(readOnly = true)
    public AccessSessionResponse switchProfile(UUID accountId, UUID sessionId, long tokenAuthVersion, UUID requestedProfileId) {
        Instant now = clock.instant();
        MemberSession session = memberSessionRepository.findById(sessionId)
                .filter(found -> found.getAccountId().equals(accountId) && found.isUsableAt(now))
                .orElseThrow(MemberSessionService::sessionUnavailable);
        // 요청 토큰의 버전과 지금 계정의 버전이 같아야 발급한다. 해석기가 확인한 뒤 버전이 올라갔으면(비밀번호 변경 등으로 기존 토큰 무효화)
        //   옛 토큰으로 새 버전의 토큰을 받는 길이 되므로 401이다(PR #42 리뷰).
        Account account = accountRepository.findById(accountId).filter(Account::isActive)
                .filter(found -> found.getAuthVersion() == tokenAuthVersion)
                .orElseThrow(MemberSessionService::sessionUnavailable);
        UUID profileId = chooseProfile(accountId, requestedProfileId);
        AccessTokenIssuer.AccessToken access =
                accessTokenIssuer.issue(accountId, sessionId, profileId, tokenAuthVersion, now, session.expiresAt());
        return new AccessSessionResponse(access.value(), access.expiresAt(), profileId);
    }

    /**
     * 근거: design/api/authentication.md "세션 사용 규칙" (다른 계정 소유이거나 없는 프로필은 404, 그 계정의 삭제된 프로필은 409)
     * 활성 계정에 활성 기본 프로필이 없으면 데이터가 깨진 것이라 500으로 둔다(GET /me/account와 같다).
     */
    private UUID chooseProfile(UUID accountId, UUID requestedProfileId) {
        if (requestedProfileId == null) {
            return accountRepository.findActiveDefaultProfileId(accountId)
                    .orElseThrow(() -> new IllegalStateException("활성 계정에 활성 기본 프로필이 없다: accountId=" + accountId));
        }
        Profile profile = profileRepository.findById(requestedProfileId)
                .filter(found -> found.getAccountId().equals(accountId))
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        if (profile.getStatus() != ProfileStatus.ACTIVE) {
            throw new ApiException(ErrorCode.PROFILE_UNAVAILABLE);
        }
        return profile.getId();
    }

    private static ApiException sessionUnavailable() {
        return new ApiException(ErrorCode.SESSION_UNAVAILABLE);
    }
}

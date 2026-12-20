package com.plasurf.api.auth.service;

import com.plasurf.api.auth.entity.Account;
import com.plasurf.api.auth.entity.MemberRefreshToken;
import com.plasurf.api.auth.entity.MemberSession;
import com.plasurf.api.auth.repository.MemberRefreshTokenRepository;
import com.plasurf.api.auth.repository.MemberSessionRepository;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 계정의 모든 회원 세션과 갱신 토큰을 폐기하고 auth_version을 올려 기존 Access JWT까지 무효로 만든다.
 * 비밀번호 재설정이 쓰고, 탈퇴 예약(#40)도 같은 폐기를 쓰도록 한곳에 둔다.
 * 근거: plasurf-docs design/authentication.md "비밀번호 설정과 재설정", policies/product-policy.md (회원 비밀번호 재설정: 모든 기존 세션·갱신 토큰 폐기)
 *
 * 잠금과 폐기를 나눈 이유: 부르는 쪽은 잠금을 모두 얻은 뒤에 시각을 읽고 상태를 확인해야 한다(PR #66, #72, #84 리뷰).
 *   잠그면서 바로 폐기하면 그 시각을 세션 잠금 전에 읽게 된다.
 * 잠금 순서: 부르는 쪽이 계정 행을 먼저 잠근다 → 세션(id 순) → 갱신 토큰(id 순). 세션 → 토큰은 갱신과 로그아웃의 순서와 같다
 *   (MemberSessionService.refresh 주석). 갱신과 로그아웃은 계정 행을 잠그지 않아 계정 → 세션과 고리가 생기지 않는다.
 *   갱신이 세션 잠금을 먼저 얻으면 이쪽은 기다렸다가, 토큰은 세션 잠금 뒤의 새 문장으로 읽어 갱신이 만든 후속 토큰까지 폐기한다.
 */
@Component
@RequiredArgsConstructor
public class AccountAccessRevoker {

    private final MemberSessionRepository memberSessionRepository;
    private final MemberRefreshTokenRepository memberRefreshTokenRepository;

    /**
     * MANDATORY: 잠금은 부르는 쪽 트랜잭션이 끝날 때까지 쥐어야 한다.
     * 전제조건: 같은 트랜잭션에서 계정 행을 MemberLocks.lockAccountAgainstLogin으로 먼저 잠갔다. 로그인은 해시를 읽기 전에 계정 행을
     *   FOR KEY SHARE로 잡으므로(MemberLoginService) 이 잠금과 부딪혀 한 줄로 선다. 그래서 진행 중인 로그인이 만든 새 세션도 커밋된 뒤에 여기서 잠겨
     *   놓치지 않는다.
     * 주의: lockAccount만 부르고 쓰면 로그인이 기다리지 않는다. 옛 비밀번호로 검증한 로그인이 여기서 읽은 뒤에 세션을 넣으면 그 세션이 남는다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public LockedAccess lock(UUID accountId) {
        List<MemberSession> sessions = memberSessionRepository.findOpenByAccountIdForUpdate(accountId);
        List<MemberRefreshToken> tokens = sessions.isEmpty() ? List.of()
                : memberRefreshTokenRepository.findActiveBySessionIdsForUpdate(sessions.stream().map(MemberSession::getId).toList());
        return new LockedAccess(sessions, tokens);
    }

    /** 잠근 세션과 그 ACTIVE 갱신 토큰 */
    public record LockedAccess(List<MemberSession> sessions, List<MemberRefreshToken> tokens) {

        /** @param now 잠금을 모두 얻은 뒤에 읽은 시각 */
        public void revokeAll(Account account, MemberSession.RevokeReason reason, Instant now) {
            sessions.forEach(session -> session.revoke(reason, now));
            tokens.forEach(token -> token.revoke(now));
            account.invalidateAccessTokens(now);
        }
    }
}

package com.plasurf.api.auth.service;

import com.plasurf.api.auth.entity.MemberSession;
import com.plasurf.api.auth.repository.MemberSessionRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.MemberLocks;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import java.time.Clock;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 현재 세션이 유효해야 하는 쓰기가 다른 행보다 먼저 거는 계정과 세션 잠금. 부르는 쪽 트랜잭션 안에서 부른다.
 * 계정 행: 같은 계정의 코드 발송, 프로필 삭제, 계정 파기를 한 줄로 세운다(design/data-model.md media).
 * 세션 행: 로그아웃과 갱신은 세션과 갱신 토큰만 잠그고 계정 행을 기다리지 않아 서로 기다리는 고리가 생기지 않는다.
 */
@Component
@RequiredArgsConstructor
class MemberSessionGuard {

    private final MemberLocks memberLocks;
    private final MemberPrincipalResolver memberPrincipalResolver;
    private final MemberSessionRepository memberSessionRepository;
    private final Clock clock;

    /**
     * 계정 행과 세션 행을 차례로 잠그고 세션, 계정, 토큰 프로필을 다시 확인한다.
     *
     * @return 잠근 세션. 뒤에 다른 잠금을 더 기다리면 requireUsable로 만료를 다시 본다
     * @throws ApiException 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE(토큰 프로필이 삭제됨)
     */
    MemberSession lock(MemberPrincipal member) {
        memberLocks.lockAccount(member.accountId());
        MemberSession session = memberSessionRepository.findByIdForUpdate(member.sessionId())
                .filter(found -> found.getAccountId().equals(member.accountId()))
                .orElseThrow(() -> new ApiException(ErrorCode.SESSION_UNAVAILABLE));
        // 시각은 잠금을 얻은 뒤에 읽는다. 먼저 읽으면 기다리는 동안 만료된 세션이 옛 시각으로 통과한다.
        requireUsable(session, clock.instant());
        memberPrincipalResolver.recheck(member);
        return session;
    }

    void requireUsable(MemberSession session, Instant now) {
        if (!session.isUsableAt(now)) {
            throw new ApiException(ErrorCode.SESSION_UNAVAILABLE);
        }
    }
}

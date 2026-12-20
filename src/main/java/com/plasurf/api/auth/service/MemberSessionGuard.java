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
     * @return 잠근 세션과 만료를 확인한 시각. 뒤에 다른 잠금을 더 기다리면 requireUsable로 만료를 다시 본다
     * @throws ApiException 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE(토큰 프로필이 삭제됨)
     */
    LockedSession lock(MemberPrincipal member) {
        memberLocks.lockAccount(member.accountId());
        return lockSession(member);
    }

    /**
     * lock과 같은 확인을 하되, 진행 중인 로그인도 커밋까지 기다리게 하는 잠금으로 계정 행을 잠근다. 계정의 세션을 모두 폐기하는 쓰기가 쓴다.
     * lock을 먼저 부른 뒤 잠금을 올리지 말고 처음부터 이 메서드를 부른다. 올리면 그 사이 들어온 로그인을 세션 행을 쥔 채 기다리게 된다.
     */
    LockedSession lockAgainstLogin(MemberPrincipal member) {
        memberLocks.lockAccountAgainstLogin(member.accountId());
        return lockSession(member);
    }

    private LockedSession lockSession(MemberPrincipal member) {
        MemberSession session = memberSessionRepository.findByIdForUpdate(member.sessionId())
                .filter(found -> found.getAccountId().equals(member.accountId()))
                .orElseThrow(() -> new ApiException(ErrorCode.SESSION_UNAVAILABLE));
        // 시각은 잠금을 얻은 뒤에 읽는다. 먼저 읽으면 기다리는 동안 만료된 세션이 옛 시각으로 통과한다.
        Instant checkedAt = clock.instant();
        requireUsable(session, checkedAt);
        memberPrincipalResolver.recheck(member);
        return new LockedSession(session, checkedAt);
    }

    void requireUsable(MemberSession session, Instant now) {
        if (!session.isUsableAt(now)) {
            throw new ApiException(ErrorCode.SESSION_UNAVAILABLE);
        }
    }

    /** checkedAt: 이 시각에 세션이 유효했다. 같은 요청의 다른 판정도 이 시각을 쓰면 만료 경계에서 서로 어긋나지 않는다. */
    record LockedSession(MemberSession session, Instant checkedAt) {
    }
}

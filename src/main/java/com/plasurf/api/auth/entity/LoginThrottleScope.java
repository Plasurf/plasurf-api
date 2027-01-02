package com.plasurf.api.auth.entity;

import java.time.Duration;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 로그인 실패 집계 대상(login_throttles.scope_type)과 회원(MEMBER) 기준 수치.
 * 근거: plasurf-docs design/authentication.md "로그인 실패 제한" 회원 표. 관리자(ADMIN) 기준은 관리자 백엔드가 정한다.
 *
 * 주의: 차단 판단은 LoginThrottleRepository의 SQL이 한다. 첫 실패는 행을 새로 넣으며 차단하지 않으므로 threshold는 2 이상이어야 한다.
 */
@Getter
@RequiredArgsConstructor
public enum LoginThrottleScope {

    /** 정규화 이메일. 15분 구간 5회 실패 → 1분, 반복 차단마다 두 배, 최대 15분 */
    ACCOUNT(5, Duration.ofMinutes(15), Duration.ofMinutes(1), Duration.ofMinutes(15)),
    /** 접속 출처 IP. 15분 구간 100회 실패 → 15분, 반복 차단마다 두 배, 최대 1시간. 여러 사용자가 한 IP를 같이 써서 넉넉하다(같은 절). */
    SOURCE(100, Duration.ofMinutes(15), Duration.ofMinutes(15), Duration.ofHours(1));

    /** login_throttles.realm. 회원 백엔드는 이 값의 행만 쓴다. */
    public static final String MEMBER_REALM = "MEMBER";

    /** expires_at: 마지막 실패 후 24시간과 blocked_until 중 늦은 시각. 근거: 같은 절 */
    public static final Duration RETENTION = Duration.ofHours(24);

    private final int threshold;
    private final Duration window;
    private final Duration firstWait;
    private final Duration maxWait;
}

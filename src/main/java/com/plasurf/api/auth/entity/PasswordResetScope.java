package com.plasurf.api.auth.entity;

import java.time.Duration;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 재설정 링크 요청 집계 대상(password_reset_requests.scope_type)과 회원(MEMBER) 한도.
 * 근거: plasurf-docs design/authentication.md "비밀번호 재설정 요청 한도"
 */
@Getter
@RequiredArgsConstructor
public enum PasswordResetScope {

    /** 접속 출처 IP */
    SOURCE(20),
    /** 정규화한 대상 이메일 */
    EMAIL(3);

    /** password_reset_requests.realm. 회원 백엔드는 이 값의 행만 쓴다. */
    public static final String MEMBER_REALM = "MEMBER";

    /** 직전 60분. DB CHECK가 expires_at = requested_at + 60분을 강제한다. */
    public static final Duration WINDOW = Duration.ofMinutes(60);

    private final int limit;
}

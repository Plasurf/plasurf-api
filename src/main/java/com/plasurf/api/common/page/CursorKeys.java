package com.plasurf.api.common.page;

import java.time.Instant;

/**
 * 커서 정렬 키 record가 생성자에서 쓰는 값 검사. 생성자가 IllegalArgumentException을 던지면 CursorCodec이 400 INVALID_CURSOR로 바꾼다.
 *
 * 검사를 키 record에 두는 이유: 키마다 필드와 허용 범위가 다르다. 코덱이 모든 키의 필드를 알고 검사하려면 리플렉션이 필요하고,
 * 새 목록 API는 키 record의 생성자에 한 줄을 더하는 것으로 같은 보호를 받는다.
 */
public final class CursorKeys {

    /**
     * 정렬 키에 받는 시각의 범위: 0001-01-01T00:00:00Z ~ 9999-12-31T23:59:59.999999999Z (UTC).
     *
     * 이유: 이 범위 밖의 Instant는 UTC OffsetDateTime으로 바꿀 수 없거나(Instant.MAX) PostgreSQL timestamptz 범위를 벗어나
     *       500이 됐다(PR #51 리뷰, 2026-12-11 확인: Instant.MAX는 DateTimeException, +300000년은 "timestamp out of range").
     * 문서에 값이 없어 정했다. PostgreSQL의 실제 범위(기원전 4713년 ~ 294276년)보다 좁게 잡은 이유: 기원전 날짜는 드라이버 변환이
     *       달력 차이로 믿기 어렵고, 서버가 발급하는 키는 앱 Clock으로 기록한 시각이라 이 범위를 벗어나지 않는다.
     */
    public static final Instant MIN_TIME = Instant.parse("0001-01-01T00:00:00Z");
    public static final Instant MAX_TIME = Instant.parse("9999-12-31T23:59:59.999999999Z");

    private CursorKeys() {
    }

    /** null은 코덱이 먼저 거절하므로 여기서 보지 않는다. */
    public static void requireStorable(Instant time) {
        if (time != null && (time.isBefore(MIN_TIME) || time.isAfter(MAX_TIME))) {
            throw new IllegalArgumentException("커서 정렬 키의 시각이 범위를 벗어났다");
        }
    }
}

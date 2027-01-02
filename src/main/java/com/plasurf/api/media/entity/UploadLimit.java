package com.plasurf.api.media.entity;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** 업로드 주소 발급 한도. 근거: plasurf-docs design/api/places-and-records.md "이미지 업로드 주소 발급"의 발급 한도 */
public final class UploadLimit {

    public static final int COUNT = 60;
    private static final Duration WINDOW = Duration.ofMinutes(60);
    /** ID의 시각은 DB 시계, created_at은 앱 시계라 어긋날 수 있어 ID 하한은 구간보다 앞으로 잡는다. */
    private static final Duration CLOCK_SKEW = Duration.ofMinutes(5);

    private UploadLimit() {
    }

    /** 이 시각보다 뒤에 만든 발급만 센다. */
    public static Instant countedAfter(Instant now) {
        return now.minus(WINDOW);
    }

    /**
     * 읽는 범위를 기본 키로 좁히는 UUIDv7 하한. 판정은 created_at으로 한다.
     * DB에서 uuidv7(interval)로 구하지 않는 이유: 조건식에 쓰면 행마다 계산하고, 따로 받으면 왕복이 는다.
     */
    public static UUID idFloor(Instant now) {
        return new UUID(countedAfter(now).minus(CLOCK_SKEW).toEpochMilli() << 16, 0L);
    }

    /** @param oldestCounted 구간 안의 발급 가운데 COUNT번째로 최근인 시각. 이 건이 구간을 벗어나면 다시 발급할 수 있다. */
    public static Duration retryAfter(Instant oldestCounted, Instant now) {
        return Duration.between(now, oldestCounted.plus(WINDOW));
    }
}

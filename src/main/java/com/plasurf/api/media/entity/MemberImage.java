package com.plasurf.api.media.entity;

import java.time.Instant;
import java.util.Locale;

/**
 * 소유 프로필이 보는 이미지 한 장. 근거: plasurf-docs design/api/places-and-records.md "이미지 처리 상태 조회"
 *
 * @param candidate 연결 가능 판정에 쓰는 값. 여기서도 같은 판정을 쓴다
 * @param storageKey 표시용 파일의 객체 키
 */
public record MemberImage(AttachCandidate candidate, String storageKey, Integer width, Integer height, String errorCode) {

    public boolean ready(Instant now) {
        return candidate.ready(now);
    }

    /** 미첨부 기한이 지난 READY는 정리 대기 중에도 deleting으로 보인다. */
    public String status(Instant now) {
        if (candidate.status().equals("READY") && !ready(now)) {
            return "deleting";
        }
        return candidate.status().toLowerCase(Locale.ROOT);
    }
}

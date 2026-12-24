package com.plasurf.api.feed.repository;

import com.plasurf.api.profile.repository.VisibleProfileSql;

/**
 * 남에게 보여 주는 저장 수에 세는 저장의 조건. 지도 HOT과 추천 장소가 같이 쓴다.
 * 근거: plasurf-docs design/api/feed-and-posts.md "지도 하이라이트 조회"(hot), "추천 장소 조회"
 *
 * 현재 공개 프로필의 전체 공개 저장 중 열람자가 볼 수 있는 것만 센다. 팔로우 중이어도 비공개 프로필과 친한 친구 공개는 세지 않는다.
 * visibleTo가 탈퇴 예약, 노출 제한, 차단을 뺀다.
 *
 * 주의: 저장 시각 조건은 여기 없다. 저장을 해제한 기록(saved_at이 빈 행)은 부르는 쪽이 saved_at 조건으로 빼야 한다.
 */
final class PublicSaveSql {

    private PublicSaveSql() {
    }

    /** 바깥 쿼리의 profile_places 별칭은 s, 그 저장의 profiles 별칭은 p다. */
    static String countableBy(String viewerIdSql) {
        return "s.visibility = 'PUBLIC' AND p.visibility = 'PUBLIC' AND " + VisibleProfileSql.visibleTo(viewerIdSql, "s.profile_id");
    }
}

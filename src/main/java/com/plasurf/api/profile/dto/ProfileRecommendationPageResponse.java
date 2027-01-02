package com.plasurf.api.profile.dto;

import java.util.List;

/**
 * 근거: plasurf-docs design/api/openapi/member/profiles.yaml ProfileRecommendationPage, design/api/profiles.md "추천 프로필 조회"
 *
 * @param nextCursor 다음 페이지가 없으면 null
 */
public record ProfileRecommendationPageResponse(List<Item> items, String nextCursor) {

    /** @param reason 추천 사유. 겹지인 후보는 늘 사유가 있어 null이 아니다 */
    public record Item(ProfileView profile, String reason) {
    }
}

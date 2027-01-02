package com.plasurf.api.place.dto;

/**
 * 회원 상세의 viewer: 장소 요약의 네 필드에 지인 저장 수와 지인 리뷰 수를 더한다.
 * 근거: plasurf-docs design/api/openapi/member/places.yaml PlaceDetailViewer, components.yaml PlaceViewer,
 *       design/api/places-and-records.md "장소 응답 형식"
 *
 * @param visitStatus wantToGo, visited 또는 null
 */
public record PlaceDetailViewer(boolean savedByMe, boolean savedByFollowing, long savedProfileCount, String visitStatus,
        long followingSavedProfileCount, long followingReviewCount) {

    public static PlaceDetailViewer of(PlaceSummary.Viewer summary, long followingSavedProfileCount, long followingReviewCount) {
        return new PlaceDetailViewer(summary.savedByMe(), summary.savedByFollowing(), summary.savedProfileCount(), summary.visitStatus(),
                followingSavedProfileCount, followingReviewCount);
    }
}

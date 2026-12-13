package com.plasurf.api.profile.repository;

/**
 * 다른 회원(viewer)이 보는 ProfileView의 판정 SQL 조각: 공개 설정 표시, 두 목록의 열람 가능 여부, 관계 수.
 * 추천 프로필에서 처음 쓰고, 다른 프로필 조회와 관계 목록이 같은 조건을 쓰도록 VisibleProfileSql 옆에 둔다.
 * 근거: plasurf-docs design/api/profiles.md "프로필 응답 형식"(ProfileView),
 *       policies/product-policy.md "프로필 기본 정보와 관계 목록", "저장 수와 관계 수", "장소 저장 사실과 대표 리뷰"
 *
 * 전제: target은 viewer에게 숨겨진 프로필이 아니다(비활성, 노출 제한이면 ProfileView 자체를 주지 않는다. 다른 프로필 조회는 404).
 * 주의: VisibleProfileSql과 같이 인자는 SQL에 그대로 이어 붙는다. 코드에 적은 열 참조나 이름 있는 파라미터만 넘긴다.
 * 별칭 wb, wf, wc는 이 조각 안에서 쓰므로 바깥 쿼리에서 쓰지 않는다.
 */
public final class ProfileViewSql {

    private ProfileViewSql() {
    }

    /**
     * 표시할 공개 설정(profiles.visibility, 대문자). 차단 관계로 기본 정보만 줄 때는 NULL이다(profiles.md ProfileView "visibility").
     */
    public static String visibility(String viewerIdSql, String targetIdSql, String targetVisibilitySql) {
        return "CASE WHEN " + blockedEitherWay(viewerIdSql, targetIdSql) + " THEN NULL ELSE " + targetVisibilitySql + " END";
    }

    /**
     * viewer가 target의 팔로워·팔로잉 목록과 저장 장소 목록을 열 수 있으면 참. 두 canView 값은 이 조건 하나를 같이 쓴다.
     *
     * - 관계 목록: 비공개 프로필의 승인되지 않은 회원은 열람 불가, 차단 관계는 열람 제한(product-policy "프로필 기본 정보와 관계 목록").
     *   표에 없는 공개 프로필은 로그인한 회원이 열람한다.
     * - 저장 장소 목록: 비공개 프로필의 기록은 승인된 팔로워만 본다(product-policy "장소 저장 사실과 대표 리뷰" 표). 승인받지 않은 회원에게는
     *   "저장·리뷰·게시글과 관계 목록·숫자는 숨긴다"(product/scenarios/member-experience.md "다른 프로필로 같은 기록과 숫자를 확인한다").
     *   공개 프로필이면 목록은 열고, 목록 안의 기록마다 공개 범위를 적용한다(profiles.md "프로필이 저장한 장소 조회").
     * 본인은 두 목록을 늘 본다(MyProfile의 두 canView는 true).
     */
    public static String listsVisibleTo(String viewerIdSql, String targetIdSql, String targetVisibilitySql) {
        return "(" + targetIdSql + " = " + viewerIdSql
                + " OR (NOT " + blockedEitherWay(viewerIdSql, targetIdSql)
                + " AND (" + targetVisibilitySql + " = 'PUBLIC' OR EXISTS (SELECT 1 FROM follows wf"
                + " WHERE wf.follower_profile_id = " + viewerIdSql + " AND wf.followed_profile_id = " + targetIdSql + "))))";
    }

    /** target을 팔로우하는 프로필 가운데 viewer가 볼 수 있는 수. 목록을 볼 수 없을 때 NULL로 바꾸는 것은 부르는 쪽이 한다. */
    public static String followerCount(String viewerIdSql, String targetIdSql) {
        return "(SELECT count(*) FROM follows wc WHERE wc.followed_profile_id = " + targetIdSql
                + " AND " + countable(viewerIdSql, "wc.follower_profile_id") + ")";
    }

    /** target이 팔로우하는 프로필 가운데 viewer가 볼 수 있는 수 */
    public static String followingCount(String viewerIdSql, String targetIdSql) {
        return "(SELECT count(*) FROM follows wc WHERE wc.follower_profile_id = " + targetIdSql
                + " AND " + countable(viewerIdSql, "wc.followed_profile_id") + ")";
    }

    /**
     * 관계 수와 관계 목록에 넣는 상대: viewer가 지금 볼 수 있는 프로필(VisibleProfileSql.visibleTo)이거나 viewer 자신.
     * "팔로워·팔로잉 수는 목록과 같은 열람 조건으로 계산한다", "차단 등으로 열람할 수 없는 항목은 표시 수에 포함하지 않는다"
     * (product-policy "저장 수와 관계 수"). viewer가 target 본인이면 MyProfile의 관계 수 기준(profiles.md MyProfile 행)과 같다.
     *
     * viewer 자신을 따로 넣는 이유: visibleTo는 노출 제한을 보므로 제한 중인 viewer는 자기 자신을 못 본다고 판정한다.
     *   본인은 자기 프로필과 제한 상태를 볼 수 있다(product-policy "삭제·차단·노출 제한").
     * target과 상대 사이의 차단은 보지 않는다: 차단하면 양쪽 팔로우를 정리하므로(product-policy "차단과 해제") 그런 follows 행은 없다.
     */
    public static String countable(String viewerIdSql, String counterpartIdSql) {
        return "(" + counterpartIdSql + " = " + viewerIdSql + " OR " + VisibleProfileSql.visibleTo(viewerIdSql, counterpartIdSql) + ")";
    }

    private static String blockedEitherWay(String viewerIdSql, String targetIdSql) {
        return "EXISTS (SELECT 1 FROM profile_blocks wb"
                + " WHERE (wb.blocker_profile_id = " + viewerIdSql + " AND wb.blocked_profile_id = " + targetIdSql + ")"
                + " OR (wb.blocker_profile_id = " + targetIdSql + " AND wb.blocked_profile_id = " + viewerIdSql + "))";
    }
}

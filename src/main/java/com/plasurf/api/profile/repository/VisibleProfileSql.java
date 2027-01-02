package com.plasurf.api.profile.repository;

/**
 * 프로필과 그 프로필 콘텐츠의 "지금 볼 수 있는가" 판정 SQL 조각. 관계 수, 관계 목록, 알림, 피드, 장소 저장 수가 같은 조건을 쓰도록 한 곳에 둔다.
 * 근거: plasurf-docs policies/product-policy.md "콘텐츠와 프로필의 공개 범위"(장소 저장 사실과 대표 리뷰, 게시글을 볼 수 있는 사람,
 *       삭제·차단·노출 제한), "저장 수와 관계 수", design/data-model.md profiles, follows, profile_blocks, moderation_actions
 *
 * 주의: 인자는 SQL에 그대로 이어 붙는다. 코드에 적은 열 참조나 이름 있는 파라미터(예: ":viewer")만 넘긴다. 같은 인자가 조각 안에
 *       여러 번 들어가므로 위치 파라미터(?)는 쓰지 않는다. 요청 값은 넣지 않는다.
 * 별칭 vp, va, vm, vb, vo, vf, vc는 이 조각 안에서 쓰므로 바깥 쿼리에서 쓰지 않는다.
 */
public final class VisibleProfileSql {

    private VisibleProfileSql() {
    }

    /** 노출 제한의 대상 종류(moderation_actions.target_type). 리뷰의 대상 ID는 profile_places.review_id다(data-model report_snapshots). */
    public enum Target {
        PROFILE, POST, REPRESENTATIVE_REVIEW
    }

    /** 프로필에 종료되지 않은 노출 제한이 있으면 참 */
    public static String restricted(String profileIdSql) {
        return restricted(Target.PROFILE, profileIdSql);
    }

    /** 대상에 종료되지 않은 노출 제한(대상 종류와 ID가 같고 ended_at이 빈 RESTRICT_VISIBILITY)이 있으면 참 */
    public static String restricted(Target target, String targetIdSql) {
        return "EXISTS (SELECT 1 FROM moderation_actions vm WHERE vm.target_type = '" + target.name() + "' AND vm.target_id = " + targetIdSql
                + " AND vm.action_type = 'RESTRICT_VISIBILITY' AND vm.ended_at IS NULL)";
    }

    /**
     * viewer가 target을 지금 볼 수 있으면 참: target 프로필과 그 계정이 ACTIVE(탈퇴 예약 제외), target에 활성 노출 제한 없음,
     * 어느 방향으로도 차단 없음.
     */
    public static String visibleTo(String viewerIdSql, String targetIdSql) {
        return "(" + available(targetIdSql) + " AND NOT " + blockedEitherWay(viewerIdSql, targetIdSql) + ")";
    }

    /**
     * target을 누구에게도 숨기지 않으면 참: 프로필과 그 계정이 ACTIVE(탈퇴 예약 제외)이고 활성 노출 제한이 없다. 차단은 보지 않는다.
     * 관계 API가 따로 쓰는 이유: 차단 관계의 대상은 404가 아니라 403(팔로우 시작)이나 관계 상태로 답한다
     * (plasurf-docs design/api/social.md "대상 확인과 반복 요청").
     */
    public static String available(String targetIdSql) {
        return "EXISTS (SELECT 1 FROM profiles vp JOIN accounts va ON va.id = vp.account_id"
                + " WHERE vp.id = " + targetIdSql + " AND vp.status = 'ACTIVE' AND va.status = 'ACTIVE'"
                + " AND NOT " + restricted("vp.id") + ")";
    }

    /** 어느 방향으로든 두 프로필 사이에 차단이 있으면 참 */
    public static String blockedEitherWay(String viewerIdSql, String targetIdSql) {
        return "EXISTS (SELECT 1 FROM profile_blocks vb"
                + " WHERE (vb.blocker_profile_id = " + viewerIdSql + " AND vb.blocked_profile_id = " + targetIdSql + ")"
                + " OR (vb.blocker_profile_id = " + targetIdSql + " AND vb.blocked_profile_id = " + viewerIdSql + "))";
    }

    /**
     * 다른 회원 viewer가 author의 게시글을 지금 볼 수 있으면 참: 작성자를 볼 수 있고(visibleTo), 작성자 프로필이 공개이거나 viewer가
     * 승인된 팔로워이고, 게시글에 활성 노출 제한이 없다. 게시글마다의 공개 범위는 없다(product-policy "게시글을 볼 수 있는 사람").
     */
    public static String postVisibleTo(String viewerIdSql, String authorIdSql, String postIdSql) {
        return "(" + visibleTo(viewerIdSql, authorIdSql)
                + " AND " + openTo(viewerIdSql, authorIdSql)
                + " AND NOT " + restricted(Target.POST, postIdSql) + ")";
    }

    /**
     * 다른 회원 viewer가 owner의 장소 기록(저장 사실과 대표 리뷰)을 지금 볼 수 있으면 참.
     * owner를 볼 수 있고, owner 프로필이 공개이거나 viewer가 승인된 팔로워이고, 기록 공개 범위가 전체 공개이거나 친한 친구 공개이면서
     * owner가 viewer를 친한 친구로 지정했다(product-policy "장소 저장 사실과 대표 리뷰" 표). 나만 보기는 다른 회원에게 거짓이다.
     *
     * 친한 친구 방향: follows(follower = owner, followed = viewer).close_friend_at. 지정하는 쪽이 팔로우하는 쪽이다
     * (data-model follows "팔로우하는 쪽이 친한 친구로 지정한 시각", product-policy "공개 설정 변경과 친한 친구").
     * 주의: viewer 자신의 기록에는 쓰지 않는다. 작성자는 공개 범위와 관계없이 자기 기록을 보므로 부르는 쪽이 따로 판정한다.
     */
    public static String recordVisibleTo(String viewerIdSql, String ownerIdSql, String visibilitySql) {
        return "(" + visibleTo(viewerIdSql, ownerIdSql)
                + " AND " + openTo(viewerIdSql, ownerIdSql)
                + " AND (" + visibilitySql + " = 'PUBLIC' OR (" + visibilitySql + " = 'CLOSE_FRIENDS' AND EXISTS (SELECT 1 FROM follows vc"
                + " WHERE vc.follower_profile_id = " + ownerIdSql + " AND vc.followed_profile_id = " + viewerIdSql
                + " AND vc.close_friend_at IS NOT NULL))))";
    }

    /** 대표 리뷰: 기록 공개 범위 조건에 더해 리뷰에 활성 노출 제한이 없다. */
    public static String reviewVisibleTo(String viewerIdSql, String ownerIdSql, String visibilitySql, String reviewIdSql) {
        return "(" + recordVisibleTo(viewerIdSql, ownerIdSql, visibilitySql)
                + " AND NOT " + restricted(Target.REPRESENTATIVE_REVIEW, reviewIdSql) + ")";
    }

    /** 프로필 공개 설정: 공개 프로필이거나 viewer가 승인된 팔로워다. follows에는 성립한 팔로우만 있다(data-model follows, follow_requests). */
    private static String openTo(String viewerIdSql, String ownerIdSql) {
        return "EXISTS (SELECT 1 FROM profiles vo WHERE vo.id = " + ownerIdSql + " AND (vo.visibility = 'PUBLIC'"
                + " OR EXISTS (SELECT 1 FROM follows vf WHERE vf.follower_profile_id = " + viewerIdSql + " AND vf.followed_profile_id = vo.id)))";
    }
}

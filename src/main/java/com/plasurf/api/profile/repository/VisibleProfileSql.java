package com.plasurf.api.profile.repository;

/**
 * 프로필의 노출 제한과 "지금 볼 수 있는 상대" 판정 SQL 조각. 관계 수, 관계 목록, 알림이 같은 조건을 쓰도록 한 곳에 둔다.
 * 근거: plasurf-docs policies/product-policy.md "저장 수와 관계 수" (수는 목록과 같은 열람 조건),
 *       design/data-model.md profiles, profile_blocks, moderation_actions (현재 노출 제한 판정)
 *
 * 주의: 인자는 SQL에 그대로 이어 붙는다. 코드에 적은 열 참조만 넘긴다(? 금지, 차단 조건에 두 번 들어간다). 요청 값은 넣지 않는다.
 * 별칭 vp, va, vm, vb는 이 조각 안에서 쓰므로 바깥 쿼리에서 쓰지 않는다.
 */
public final class VisibleProfileSql {

    private VisibleProfileSql() {
    }

    /** 프로필에 종료되지 않은 노출 제한이 있으면 참 */
    public static String restricted(String profileIdSql) {
        return "EXISTS (SELECT 1 FROM moderation_actions vm WHERE vm.target_type = 'PROFILE' AND vm.target_id = " + profileIdSql
                + " AND vm.action_type = 'RESTRICT_VISIBILITY' AND vm.ended_at IS NULL)";
    }

    /**
     * viewer가 target을 지금 볼 수 있으면 참: target 프로필과 그 계정이 ACTIVE(탈퇴 예약 제외), target에 활성 노출 제한 없음,
     * 어느 방향으로도 차단 없음.
     */
    public static String visibleTo(String viewerIdSql, String targetIdSql) {
        return "EXISTS (SELECT 1 FROM profiles vp JOIN accounts va ON va.id = vp.account_id"
                + " WHERE vp.id = " + targetIdSql + " AND vp.status = 'ACTIVE' AND va.status = 'ACTIVE'"
                + " AND NOT " + restricted("vp.id")
                + " AND NOT EXISTS (SELECT 1 FROM profile_blocks vb"
                + " WHERE (vb.blocker_profile_id = " + viewerIdSql + " AND vb.blocked_profile_id = vp.id)"
                + " OR (vb.blocker_profile_id = vp.id AND vb.blocked_profile_id = " + viewerIdSql + ")))";
    }
}

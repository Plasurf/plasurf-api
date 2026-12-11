package com.plasurf.api.profile.entity;

import java.util.UUID;

/**
 * 추천 프로필 후보 하나: 현재 프로필이 팔로우하는 프로필 가운데 지금 볼 수 있는 mutualCount명이 이 프로필을 팔로우한다(겹지인).
 * 근거: plasurf-docs design/api/profiles.md "추천 프로필 조회"
 *
 * @param mutualCount 겹지인 수. 후보는 겹지인이 있어야 하므로 1 이상이다
 */
public record MutualFollowCandidate(UUID profileId, int mutualCount) {

    /** 추천 사유 문구. 근거: profiles.md "추천 프로필 조회" "`reason`은 `내가 팔로우하는 {겹지인 수}명이 팔로우`다" */
    public String reason() {
        return "내가 팔로우하는 " + mutualCount + "명이 팔로우";
    }

    public SortKey sortKey() {
        return new SortKey(mutualCount, profileId);
    }

    /**
     * 커서에 담는 정렬 키(겹지인 수 내림차순, 같으면 프로필 id 내림차순). 이 키보다 뒤의 후보가 다음 페이지다.
     * 서버는 1 이상만 발급하므로 0 이하는 생성자가 거절한다. 커서에서 읽을 때 던지면 400 INVALID_CURSOR다(CursorCodec).
     * mutualCount를 long이 아니라 int로 둔 이유: 코덱은 읽은 키를 다시 JSON 트리로 만들어 커서 안의 키와 비교하는데, 커서의 작은 정수는
     *   IntNode로, long 필드는 LongNode로 만들어져 값이 같아도 다르다고 판정했다(2026-12-11 테스트에서 정상 커서가 400). 겹지인 수는
     *   내가 팔로우하는 프로필 수를 넘지 않아 int로 충분하다.
     */
    public record SortKey(int mutualCount, UUID id) {

        /**
         * id null 거부: 지금은 CursorCodec이 키의 null 필드를 먼저 거절한다(FAIL_ON_NULL_CREATOR_PROPERTIES). 그 설정을 빼 보니
         * {"mutualCount":1,"id":null} 커서가 200 빈 페이지로 나갔다(SQL 행 비교가 NULL. 2026-12-11 확인, PR #57 리뷰).
         * 코덱 설정에만 기대지 않고 키가 스스로 막는다.
         */
        public SortKey {
            if (id == null) {
                throw new IllegalArgumentException("정렬 키의 프로필 ID가 없다");
            }
            if (mutualCount < 1) {
                throw new IllegalArgumentException("겹지인 수는 1 이상이다");
            }
        }
    }
}

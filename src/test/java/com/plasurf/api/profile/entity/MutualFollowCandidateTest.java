package com.plasurf.api.profile.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.profile.entity.MutualFollowCandidate.SortKey;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs 86f059e(PR 14) design/api/profiles.md "추천 프로필 조회" */
@DisplayName("겹지인 후보")
class MutualFollowCandidateTest {

    private static final UUID ID = UUID.fromString("00000000-0000-7000-8000-000000000001");

    @Test
    @DisplayName("추천 사유는 '내가 팔로우하는 {겹지인 수}명이 팔로우'다")
    void reason() {
        MutualFollowCandidate candidate = new MutualFollowCandidate(ID, 12);

        String reason = candidate.reason();

        assertThat(reason).isEqualTo("내가 팔로우하는 12명이 팔로우");
    }

    @Test
    @DisplayName("정렬 키는 겹지인 수와 프로필 ID다")
    void sortKey() {
        MutualFollowCandidate candidate = new MutualFollowCandidate(ID, 3);

        SortKey key = candidate.sortKey();

        assertThat(key).isEqualTo(new SortKey(3, ID));
    }

    @Test
    @DisplayName("정렬 키의 겹지인 수는 1부터 받고 0 이하는 거절한다")
    void sortKeyLowerBound() {
        assertThat(new SortKey(1, ID).mutualCount()).isEqualTo(1);
        assertThatThrownBy(() -> new SortKey(0, ID)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new SortKey(-1, ID)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("정렬 키의 프로필 ID가 null이면 거절한다")
    void sortKeyRejectsNullId() {
        assertThatThrownBy(() -> new SortKey(1, null)).isInstanceOf(IllegalArgumentException.class);
    }
}

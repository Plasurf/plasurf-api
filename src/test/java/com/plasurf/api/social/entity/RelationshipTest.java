package com.plasurf.api.social.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.error.ApiException;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/api/social.md "관계 상태와 요청 처리", "대상 확인과 반복 요청"(plasurf-docs PR #18) */
@DisplayName("관계 상태")
class RelationshipTest {

    private static final UUID REQUEST = UUID.randomUUID();

    private static Relationship of(boolean blockedByViewer, boolean blockingViewer, boolean following, boolean closeFriend, UUID pending) {
        return new Relationship(true, false, blockedByViewer, blockingViewer, following, closeFriend, pending);
    }

    @Test
    @DisplayName("팔로우 중이면 대기 요청이 남아 있어도 following이고 requestId는 null이다")
    void followingWins() {
        Relationship relationship = of(false, false, true, true, REQUEST);

        assertThat(relationship.followState()).isEqualTo(FollowState.FOLLOWING);
        assertThat(relationship.requestId()).isNull();
        assertThat(relationship.closeFriendShown()).isTrue();
    }

    @Test
    @DisplayName("팔로우가 없고 대기 요청이 있으면 requested와 그 요청 ID다")
    void requested() {
        Relationship relationship = of(false, false, false, false, REQUEST);

        assertThat(relationship.followState()).isEqualTo(FollowState.REQUESTED);
        assertThat(relationship.requestId()).isEqualTo(REQUEST);
    }

    @Test
    @DisplayName("어느 방향이든 차단이면 행이 있어도 none, requestId null, closeFriend false다. blocked는 내가 차단했을 때만 참이다")
    void blockedEitherWay() {
        Relationship mine = of(true, false, true, true, REQUEST);
        Relationship theirs = of(false, true, true, true, REQUEST);

        assertThat(mine.followState()).isEqualTo(FollowState.NONE);
        assertThat(mine.requestId()).isNull();
        assertThat(mine.closeFriendShown()).isFalse();
        assertThat(mine.blocked()).isTrue();
        assertThat(theirs.followState()).isEqualTo(FollowState.NONE);
        assertThat(theirs.blocked()).isFalse();
        assertThatThrownBy(mine::requireNotBlocked).isInstanceOf(ApiException.class).hasMessage("FORBIDDEN");
        assertThatThrownBy(theirs::requireNotBlocked).isInstanceOf(ApiException.class).hasMessage("FORBIDDEN");
    }

    @Test
    @DisplayName("자기 자신이면 403, 숨김이면 404다")
    void targetChecks() {
        UUID me = UUID.randomUUID();
        Relationship hidden = new Relationship(false, false, false, false, false, false, null);

        assertThatThrownBy(() -> Relationship.rejectSelf(me, me)).isInstanceOf(ApiException.class).hasMessage("FORBIDDEN");
        assertThatThrownBy(hidden::requireAvailable).isInstanceOf(ApiException.class).hasMessage("NOT_FOUND");
        Relationship.rejectSelf(me, UUID.randomUUID());
        of(false, false, false, false, null).requireAvailable();
    }
}

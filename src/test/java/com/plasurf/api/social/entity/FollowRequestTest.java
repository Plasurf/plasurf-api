package com.plasurf.api.social.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.error.ApiException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/api/social.md "관계 상태와 요청 처리"(승인과 거절은 수신자, 취소는 발신자. 다른 결정이 먼저 끝났으면 409) */
@DisplayName("팔로우 요청")
class FollowRequestTest {

    private static final UUID REQUESTER = UUID.randomUUID();
    private static final UUID TARGET = UUID.randomUUID();

    private static FollowRequest request(FollowRequestStatus status) {
        return new FollowRequest(UUID.randomUUID(), REQUESTER, TARGET, status, Instant.EPOCH);
    }

    @Test
    @DisplayName("수신자는 승인과 거절, 발신자는 취소만 할 수 있다")
    void authorize() {
        FollowRequest request = request(FollowRequestStatus.PENDING);

        request.authorize(TARGET, FollowDecision.APPROVE);
        request.authorize(TARGET, FollowDecision.REJECT);
        request.authorize(REQUESTER, FollowDecision.CANCEL);
        assertThatThrownBy(() -> request.authorize(REQUESTER, FollowDecision.APPROVE)).isInstanceOf(ApiException.class).hasMessage("FORBIDDEN");
        assertThatThrownBy(() -> request.authorize(REQUESTER, FollowDecision.REJECT)).isInstanceOf(ApiException.class).hasMessage("FORBIDDEN");
        assertThatThrownBy(() -> request.authorize(TARGET, FollowDecision.CANCEL)).isInstanceOf(ApiException.class).hasMessage("FORBIDDEN");
        assertThatThrownBy(() -> request.authorize(UUID.randomUUID(), FollowDecision.APPROVE)).isInstanceOf(ApiException.class)
                .hasMessage("FORBIDDEN");
    }

    @Test
    @DisplayName("상대는 당사자가 아닌 쪽이다")
    void counterpart() {
        FollowRequest request = request(FollowRequestStatus.PENDING);

        assertThat(request.counterpartOf(TARGET)).isEqualTo(REQUESTER);
        assertThat(request.counterpartOf(REQUESTER)).isEqualTo(TARGET);
    }

    @Test
    @DisplayName("같은 결정으로 끝나 있으면 통과하고, 다른 결정으로 끝나 있으면 409 FOLLOW_REQUEST_RESOLVED다")
    void resolvedAs() {
        request(FollowRequestStatus.APPROVED).requireResolvedAs(FollowDecision.APPROVE);
        request(FollowRequestStatus.REJECTED).requireResolvedAs(FollowDecision.REJECT);
        request(FollowRequestStatus.CANCELED).requireResolvedAs(FollowDecision.CANCEL);

        assertThatThrownBy(() -> request(FollowRequestStatus.APPROVED).requireResolvedAs(FollowDecision.REJECT))
                .isInstanceOf(ApiException.class).hasMessage("FOLLOW_REQUEST_RESOLVED");
        assertThatThrownBy(() -> request(FollowRequestStatus.CANCELED).requireResolvedAs(FollowDecision.APPROVE))
                .isInstanceOf(ApiException.class).hasMessage("FOLLOW_REQUEST_RESOLVED");
    }
}

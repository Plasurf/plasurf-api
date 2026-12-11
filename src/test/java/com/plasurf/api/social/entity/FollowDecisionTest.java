package com.plasurf.api.social.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.error.ApiException;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/api/openapi/member/social.yaml FollowRequestDecision, listFollowRequests direction, FollowRequest.status */
@DisplayName("요청 결정, 방향, 상태 값")
class FollowDecisionTest {

    @Test
    @DisplayName("결정은 approve, reject, cancel만 받고 각각 APPROVED, REJECTED, CANCELED로 끝난다")
    void decisions() {
        assertThat(FollowDecision.parse("approve").result()).isEqualTo(FollowRequestStatus.APPROVED);
        assertThat(FollowDecision.parse("reject").result()).isEqualTo(FollowRequestStatus.REJECTED);
        assertThat(FollowDecision.parse("cancel").result()).isEqualTo(FollowRequestStatus.CANCELED);
        for (String bad : Arrays.asList(null, "", "APPROVE", "approved", " approve")) {
            assertThatThrownBy(() -> FollowDecision.parse(bad)).isInstanceOf(ApiException.class).hasMessage("VALIDATION_FAILED");
        }
    }

    @Test
    @DisplayName("방향은 received, sent만 받는다")
    void directions() {
        assertThat(FollowRequestDirection.parse("received")).isEqualTo(FollowRequestDirection.RECEIVED);
        assertThat(FollowRequestDirection.parse("sent")).isEqualTo(FollowRequestDirection.SENT);
        for (String bad : Arrays.asList(null, "", "Sent", "all")) {
            assertThatThrownBy(() -> FollowRequestDirection.parse(bad)).isInstanceOf(ApiException.class).hasMessage("VALIDATION_FAILED");
        }
    }

    @Test
    @DisplayName("응답 상태 값은 소문자이고 DB의 CANCELED는 cancelled다")
    void statusApiValues() {
        assertThat(FollowRequestStatus.CANCELED.apiValue()).isEqualTo("cancelled");
        assertThat(FollowRequestStatus.PENDING.apiValue()).isEqualTo("pending");
        assertThat(FollowState.REQUESTED.apiValue()).isEqualTo("requested");
    }
}

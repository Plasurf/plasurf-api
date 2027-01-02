package com.plasurf.api.social.dto;

import jakarta.validation.constraints.NotNull;

/**
 * 근거: plasurf-docs design/api/openapi/member/social.yaml decideFollowRequest, FollowRequestDecision (본문 필수, decision 필수)
 * 생략과 null은 @NotNull이 공통 400 VALIDATION_FAILED로 막는다. 정한 값인지는 FollowDecision.parse가 본다.
 *
 * @param decision approve, reject, cancel 중 하나
 */
public record FollowRequestDecisionRequest(@NotNull String decision) {
}

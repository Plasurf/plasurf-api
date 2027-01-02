package com.plasurf.api.social.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.Arrays;

/**
 * 팔로우 요청 결정. 승인과 거절은 수신자, 취소는 발신자가 한다.
 * 근거: plasurf-docs design/api/social.md "팔로우 요청 승인·거절·취소", "관계 상태와 요청 처리",
 *       design/api/openapi/member/social.yaml FollowRequestDecision
 */
public enum FollowDecision {

    APPROVE("approve", FollowRequestStatus.APPROVED, Party.TARGET),
    REJECT("reject", FollowRequestStatus.REJECTED, Party.TARGET),
    CANCEL("cancel", FollowRequestStatus.CANCELED, Party.REQUESTER);

    /** 결정할 수 있는 쪽 */
    public enum Party {
        REQUESTER, TARGET
    }

    private final String apiValue;
    private final FollowRequestStatus result;
    private final Party decider;

    FollowDecision(String apiValue, FollowRequestStatus result, Party decider) {
        this.apiValue = apiValue;
        this.result = result;
        this.decider = decider;
    }

    /**
     * @param value 본문의 decision 원문
     * @throws ApiException 400 VALIDATION_FAILED: 정한 값이 아니다(대소문자도 맞아야 한다)
     */
    public static FollowDecision parse(String value) {
        return Arrays.stream(values())
                .filter(decision -> decision.apiValue.equals(value))
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.VALIDATION_FAILED));
    }

    /** 이 결정으로 요청이 끝나는 상태 */
    public FollowRequestStatus result() {
        return result;
    }

    public Party decider() {
        return decider;
    }
}

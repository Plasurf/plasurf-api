package com.plasurf.api.auth.dto;

import java.util.UUID;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * 근거: plasurf-docs design/api/openapi/member/authentication.yaml refreshSession (본문 필수, profileId uuid 생략 가능)
 * profileId를 생략하면 기본 프로필을 쓴다. 정규 UUID 문자열만 받는 이유는 SignupEmailVerificationRequest.CanonicalUuidOnly에 있다.
 */
public record SessionRefreshRequest(@JsonDeserialize(using = SessionRefreshRequest.OmittableUuid.class) UUID profileId) {

    /**
     * 생략은 null로 받고, null을 명시하면 공통 400 VALIDATION_FAILED. 계약의 profileId는 nullable이 아니라 생략만 허용한다.
     * 이유: Jackson은 null에 커스텀 역직렬화기를 부르지 않아 {"profileId": null}이 생략과 같이 기본 프로필로 갔다(PR #34 2차 리뷰).
     * @JsonSetter(nulls = Nulls.FAIL)은 버렸다: record의 생성자 인자는 생략도 null 처리를 거쳐 {}까지 400이 됐다.
     */
    static class OmittableUuid extends SignupEmailVerificationRequest.CanonicalUuidOnly {

        @Override
        public UUID getNullValue(DeserializationContext context) {
            return context.reportInputMismatch(this, "profileId는 null일 수 없다");
        }

        @Override
        public Object getAbsentValue(DeserializationContext context) {
            return null;
        }
    }
}

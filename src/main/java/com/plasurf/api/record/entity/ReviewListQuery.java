package com.plasurf.api.record.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.UUID;

/**
 * 장소의 대표 리뷰 목록 조회 조건: 지인 리뷰(scope=following) 또는 작성자 지정(profileId) 중 하나.
 * 근거: plasurf-docs design/api/places-and-records.md "장소의 대표 리뷰 목록 조회", openapi member/records.yaml
 *       listPlaceRepresentativeReviews(profileId format uuid)
 *
 * @param author 작성자 지정 조회면 그 프로필 ID, 지인 리뷰면 null
 */
public record ReviewListQuery(UUID author) {

    public boolean following() {
        return author == null;
    }

    /**
     * 둘 다 보내거나 둘 다 생략하거나, scope가 following이 아니거나, 작성자 지정에 cursor나 limit를 보내면 400(문서).
     * profileId가 UUID 표준 표기(36자)가 아니어도 같은 400이다.
     *
     * @param scope, profileId 쿼리 원문. 보내지 않았으면 null
     * @param pageOptionSent cursor나 limit를 보냈다(빈 값 포함)
     * @throws ApiException 400 VALIDATION_FAILED
     */
    public static ReviewListQuery parse(String scope, String profileId, boolean pageOptionSent) {
        if ((scope == null) == (profileId == null)) {
            throw invalid();
        }
        if (scope != null) {
            if (!scope.equals("following")) {
                throw invalid();
            }
            return new ReviewListQuery(null);
        }
        if (pageOptionSent) {
            throw invalid();
        }
        return new ReviewListQuery(uuid(profileId));
    }

    private static UUID uuid(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (value.length() != 36 || !id.toString().equalsIgnoreCase(value)) {
                throw invalid();
            }
            return id;
        } catch (IllegalArgumentException e) {
            throw invalid();
        }
    }

    private static ApiException invalid() {
        return new ApiException(ErrorCode.VALIDATION_FAILED);
    }
}

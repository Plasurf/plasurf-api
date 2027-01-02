package com.plasurf.api.record.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.place.entity.PlaceNameTerm;
import java.util.HashMap;
import java.util.Map;

/**
 * 내 장소 기록 목록의 조회 조건. 보낸 조건을 모두 적용한 뒤 페이지를 나눈다.
 * 근거: plasurf-docs design/api/places-and-records.md "내 장소 기록 목록 조회", design/api/openapi/member/records.yaml listMyPlaceRecords,
 *       policies/product-policy.md "공통 입력 기준"
 *
 * @param visitStatus 없으면 조건 없음. unset은 NONE(방문 상태가 null인 기록)
 * @param visibility 없으면 조건 없음
 * @param placeName NFC로 정규화하고 공백을 모두 지운 장소명 검색어(PlaceNameTerm). 정리 뒤 비었거나 보내지 않았으면 null(조건 없음)
 */
public record MyPlaceRecordFilter(RecordView view, VisitStatus visitStatus, RecordVisibility visibility, String placeName) {

    /** visitStatus 쿼리에서 방문 상태가 없는 기록을 고르는 값(records.yaml listMyPlaceRecords visitStatus) */
    static final String UNSET = "unset";

    /**
     * 쿼리 원문을 조건으로 바꾼다. 값은 대소문자까지 정한 값과 같아야 한다. 빈 값(view=)도 정한 값이 아니라 오류다.
     * 같은 이름을 여러 번 보낸 요청은 부르는 쪽(컨트롤러)이 먼저 거절한다. 여기에는 쿼리마다 원문 값 하나가 온다.
     *
     * @param view 필수. 없으면(null) 오류
     * @param q 검색어 원문
     * @throws ApiException 400 VALIDATION_FAILED(common.yaml InvalidPage. 문서가 조회 조건 오류에 정한 코드다)
     */
    public static MyPlaceRecordFilter parse(String view, String visitStatus, String visibility, String q) {
        return new MyPlaceRecordFilter(
                RecordView.ofCode(view).orElseThrow(MyPlaceRecordFilter::invalid),
                visitStatus == null ? null : visitStatusOf(visitStatus),
                visibility == null ? null : RecordVisibility.ofCode(visibility).orElseThrow(MyPlaceRecordFilter::invalid),
                PlaceNameTerm.of(q));
    }

    /**
     * 커서 범위에 넣는 조회 조건(CursorScope.conditions). 다른 view나 필터에 발급된 커서를 400 INVALID_CURSOR로 거절하려는 것이다
     * (design/api/README.md "페이지 조회"). 없는 조건은 넣지 않는다. 검색어는 정리한 값을 넣어, 띄어쓰기만 다른 같은 검색은 같은 조건으로 본다.
     */
    public Map<String, String> cursorConditions() {
        Map<String, String> conditions = new HashMap<>();
        conditions.put("view", view.code());
        if (visitStatus != null) {
            conditions.put("visitStatus", visitStatus == VisitStatus.NONE ? UNSET : visitStatus.code());
        }
        if (visibility != null) {
            conditions.put("visibility", visibility.code());
        }
        if (placeName != null) {
            conditions.put(PlaceNameTerm.CURSOR_CONDITION, placeName);
        }
        return conditions;
    }

    private static VisitStatus visitStatusOf(String code) {
        if (UNSET.equals(code)) {
            return VisitStatus.NONE;
        }
        for (VisitStatus status : VisitStatus.values()) {
            if (status != VisitStatus.NONE && status.code().equals(code)) {
                return status;
            }
        }
        throw invalid();
    }

    private static ApiException invalid() {
        return new ApiException(ErrorCode.VALIDATION_FAILED);
    }
}

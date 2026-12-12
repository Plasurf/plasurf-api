package com.plasurf.api.record.entity;

import com.plasurf.api.common.json.FieldChange;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/**
 * 형식과 값 범위 검사를 마친 내 장소 기록 변경 요청(RecordPatchRequest.parse가 만든다). 보내지 않은 필드는 null이다.
 * 근거: plasurf-docs design/api/places-and-records.md "변경 요청 필드", "리뷰 쓰기·수정·삭제", openapi member/records.yaml RecordPatch
 *
 * @param savedIconCode 제공된 저장 아이콘 코드 또는 null
 * @param memo 공통 입력 처리를 마친 값. 비면 null
 * @param visitStatus 방문 상태를 지우면 VisitStatus.NONE
 * @param review 리뷰를 바꾸지 않으면 null
 */
public record RecordPatch(Boolean saved, FieldChange<String> savedIconCode, FieldChange<String> memo, VisitStatus visitStatus,
        RecordVisibility visibility, ReviewEdit review) {

    /**
     * @param expected 새 리뷰면 null, 기존 리뷰 변경과 삭제면 화면에서 본 리뷰
     * @param content 리뷰 삭제(representativeReview: null)면 null
     */
    public record ReviewEdit(ExpectedReview expected, ReviewPatch content) {

        public boolean deletes() {
            return content == null;
        }
    }

    /** @param version 받은 문자열 그대로(ContentVersion). 정수로 바꾸지 않고 현재 버전의 문자열 표현과 비교한다 */
    public record ExpectedReview(UUID id, String version) {
    }

    /**
     * 보내지 않은 구성 요소는 null(기존 리뷰면 유지, 새 리뷰면 없음).
     *
     * @param rating 1~5, 0.5 단위로 확인했고 소수 한 자리로 맞춘 값. null로 지울 수 있다
     * @param text 공통 입력 처리를 마친 값. 비면 null
     * @param photoIds 순서 그대로, 중복 없음, 최대 10개. null은 보낼 수 없다(빈 목록으로 지운다)
     */
    public record ReviewPatch(FieldChange<BigDecimal> rating, FieldChange<String> text, FieldChange<List<UUID>> photoIds) {
    }
}

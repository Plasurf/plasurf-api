package com.plasurf.api.record.dto;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.json.FieldChange;
import com.plasurf.api.common.json.JsonBody;
import com.plasurf.api.common.text.InputText;
import com.plasurf.api.place.entity.SavedPlaceIcon;
import com.plasurf.api.record.entity.RecordPatch;
import com.plasurf.api.record.entity.RecordPatch.ExpectedReview;
import com.plasurf.api.record.entity.RecordPatch.ReviewEdit;
import com.plasurf.api.record.entity.RecordPatch.ReviewPatch;
import com.plasurf.api.record.entity.RecordVisibility;
import com.plasurf.api.record.entity.VisitStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 내 장소 기록 변경 본문을 읽어 형식과 값 범위를 검사한다(검사 순서의 "본문 형식과 값 범위(400)" 단계).
 * 근거: plasurf-docs design/api/places-and-records.md "내 장소 기록 변경", "변경 요청 필드", "리뷰 쓰기·수정·삭제",
 *       openapi member/records.yaml RecordPatch, ReviewPatch, ExistingReviewVersion, common.yaml ContentVersion
 *
 * JSON 트리로 읽는 이유는 JsonBody에 있다. null을 받지 않는 필드는 saved, visibility, photoIds다.
 * 이 단계의 오류는 모두 400 VALIDATION_FAILED다. 아이콘 코드가 제공된 코드가 아닌 것도 값 범위로 여기서 거절한다. 저장 상태와 아이콘의
 * 조합은 최종 상태를 알아야 해서 PlaceRecordState.apply가 본다.
 */
public final class RecordPatchRequest {

    /** 근거: plasurf-docs design/api/places-and-records.md "변경 요청 필드" memo, data-model profile_places.memo */
    static final int MEMO_MAX_LENGTH = 500;
    /** 근거: plasurf-docs design/api/places-and-records.md "리뷰 쓰기·수정·삭제", data-model profile_places.review */
    static final int REVIEW_TEXT_MAX_LENGTH = 2_000;
    /** 근거: 같은 절의 photoIds "최대 10개", data-model profile_place_photos.position 1~10 */
    static final int REVIEW_PHOTOS_MAX = 10;
    /** 근거: 같은 절의 rating "1~5점, 0.5점 단위" */
    private static final BigDecimal RATING_MIN = BigDecimal.ONE;
    private static final BigDecimal RATING_MAX = BigDecimal.valueOf(5);

    private static final Set<String> FIELDS = Set.of("saved", "savedPlaceIconCode", "memo", "visitStatus", "visibility",
            "representativeReview", "expectedReview");
    private static final Set<String> REVIEW_FIELDS = Set.of("rating", "text", "photoIds");
    private static final Set<String> EXPECTED_FIELDS = Set.of("id", "version");
    /** common.yaml ContentVersion pattern */
    private static final Pattern VERSION = Pattern.compile("^[1-9][0-9]*$");

    private RecordPatchRequest() {
    }

    /** @throws ApiException 400 VALIDATION_FAILED(JSON이 아님 포함) */
    public static RecordPatch parse(JsonMapper mapper, byte[] body) {
        return parse(JsonBody.read(mapper, body));
    }

    /** @throws ApiException 400 VALIDATION_FAILED */
    static RecordPatch parse(JsonNode body) {
        JsonNode root = JsonBody.object(body, FIELDS);
        if (root.isEmpty()) {
            throw invalid();
        }
        Boolean saved = root.has("saved") ? bool(root.get("saved")) : null;
        FieldChange<String> icon = root.has("savedPlaceIconCode") ? new FieldChange<>(icon(root.get("savedPlaceIconCode"))) : null;
        FieldChange<String> memo = root.has("memo") ? new FieldChange<>(InputText.optional(JsonBody.nullableString(root.get("memo")), MEMO_MAX_LENGTH))
                : null;
        VisitStatus visitStatus = root.has("visitStatus") ? visitStatus(root.get("visitStatus")) : null;
        RecordVisibility visibility = root.has("visibility")
                ? RecordVisibility.ofCode(JsonBody.string(root.get("visibility"))).orElseThrow(RecordPatchRequest::invalid) : null;
        return new RecordPatch(saved, icon, memo, visitStatus, visibility, reviewEdit(root));
    }

    /**
     * representativeReview와 expectedReview는 함께 보내거나 함께 생략한다(records.yaml dependentRequired).
     * representativeReview: null(삭제)이면 expectedReview는 기존 리뷰여야 한다(같은 스키마의 if/then).
     */
    private static ReviewEdit reviewEdit(JsonNode root) {
        boolean hasContent = root.has("representativeReview");
        if (hasContent != root.has("expectedReview")) {
            throw invalid();
        }
        if (!hasContent) {
            return null;
        }
        JsonNode expectedNode = root.get("expectedReview");
        ExpectedReview expected = expectedNode.isNull() ? null : expected(expectedNode);
        JsonNode contentNode = root.get("representativeReview");
        if (contentNode.isNull()) {
            if (expected == null) {
                throw invalid();
            }
            return new ReviewEdit(expected, null);
        }
        JsonNode content = JsonBody.object(contentNode, REVIEW_FIELDS);
        FieldChange<BigDecimal> rating = content.has("rating") ? new FieldChange<>(rating(content.get("rating"))) : null;
        FieldChange<String> text = content.has("text")
                ? new FieldChange<>(InputText.optional(JsonBody.nullableString(content.get("text")), REVIEW_TEXT_MAX_LENGTH)) : null;
        FieldChange<List<UUID>> photoIds = content.has("photoIds") ? new FieldChange<>(JsonBody.uuids(content.get("photoIds"), REVIEW_PHOTOS_MAX)) : null;
        return new ReviewEdit(expected, new ReviewPatch(rating, text, photoIds));
    }

    private static ExpectedReview expected(JsonNode node) {
        JsonNode expected = JsonBody.object(node, EXPECTED_FIELDS);
        if (!expected.has("id") || !expected.has("version")) {
            throw invalid();
        }
        String version = JsonBody.string(expected.get("version"));
        if (!VERSION.matcher(version).matches()) {
            throw invalid();
        }
        return new ExpectedReview(JsonBody.uuid(expected.get("id")), version);
    }

    /** null이거나 1~5의 0.5 단위 숫자. 소수 한 자리로 맞춰 돌려준다(DB numeric(2,1)과 같은 표현). */
    private static BigDecimal rating(JsonNode node) {
        if (node.isNull()) {
            return null;
        }
        if (!node.isNumber()) {
            throw invalid();
        }
        BigDecimal value = node.decimalValue();
        // 범위를 먼저 본다. 0.5 단위 연산을 먼저 하면 지수가 극단적인 값(100e2147483647)에서 stripTrailingZeros의 스케일이 넘쳐
        // ArithmeticException(500)이 났다(PR #66 4차 리뷰). 1~5 안의 값만 남으면 연산 결과의 스케일이 넘치지 않는다.
        if (value.compareTo(RATING_MIN) < 0 || value.compareTo(RATING_MAX) > 0) {
            throw invalid();
        }
        if (value.multiply(BigDecimal.TWO).stripTrailingZeros().scale() > 0) {
            throw invalid();
        }
        return value.setScale(1, RoundingMode.UNNECESSARY);
    }

    private static String icon(JsonNode node) {
        if (node.isNull()) {
            return null;
        }
        return SavedPlaceIcon.ofCode(JsonBody.string(node)).orElseThrow(RecordPatchRequest::invalid).code();
    }

    private static VisitStatus visitStatus(JsonNode node) {
        if (node.isNull()) {
            return VisitStatus.NONE;
        }
        String code = JsonBody.string(node);
        return switch (code) {
            case "wantToGo" -> VisitStatus.WANT_TO_GO;
            case "visited" -> VisitStatus.VISITED;
            default -> throw invalid();
        };
    }

    private static boolean bool(JsonNode node) {
        if (!node.isBoolean()) {
            throw invalid();
        }
        return node.booleanValue();
    }

    private static ApiException invalid() {
        return new ApiException(ErrorCode.VALIDATION_FAILED);
    }
}

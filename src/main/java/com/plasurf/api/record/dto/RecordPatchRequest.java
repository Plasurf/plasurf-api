package com.plasurf.api.record.dto;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.text.InputText;
import com.plasurf.api.place.entity.SavedPlaceIcon;
import com.plasurf.api.record.entity.FieldChange;
import com.plasurf.api.record.entity.RecordPatch;
import com.plasurf.api.record.entity.RecordPatch.ExpectedReview;
import com.plasurf.api.record.entity.RecordPatch.ReviewEdit;
import com.plasurf.api.record.entity.RecordPatch.ReviewPatch;
import com.plasurf.api.record.entity.RecordVisibility;
import com.plasurf.api.record.entity.VisitStatus;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 내 장소 기록 변경 본문을 읽어 형식과 값 범위를 검사한다(검사 순서의 "본문 형식과 값 범위(400)" 단계).
 * 근거: plasurf-docs design/api/places-and-records.md "내 장소 기록 변경", "변경 요청 필드", "리뷰 쓰기·수정·삭제",
 *       openapi member/records.yaml RecordPatch, ReviewPatch, ExistingReviewVersion, common.yaml ContentVersion
 *
 * 레코드 바인딩 대신 JSON 트리로 읽는 이유: "보내지 않음"과 "null"을 나눠야 하고, 정하지 않은 필드와 null을 받지 않는 필드(saved,
 * visibility, photoIds)를 400으로 거절해야 한다. Jackson 바인딩은 둘 다 null로 만들어 구분할 수 없다.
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

    /**
     * 본문 바이트를 앱의 JSON 설정 그대로 읽되, 소수는 BigDecimal로 읽는다.
     * 이유: double로 읽으면 4.5000000000000001이 4.5로 바뀌어 0.5 단위 검사를 통과했다(PR #66 2차 리뷰). 앱 전체 설정을 바꾸지 않으려고
     * 이 요청을 읽을 때만 켠다.
     *
     * @throws ApiException 400 VALIDATION_FAILED(JSON이 아님 포함)
     */
    public static RecordPatch parse(JsonMapper mapper, byte[] body) {
        JsonNode tree;
        try {
            tree = mapper.readerFor(JsonNode.class).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue(body);
        } catch (JacksonException | NumberFormatException e) {
            // NumberFormatException: BigDecimal로 읽을 수 없는 지수(1e-2147483648 등)는 Jackson이 JacksonException으로 감싸지 않고
            // 그대로 던졌다(2026-12-12 확인, PR #66 4차 리뷰). 숫자 형식 오류라 같은 400이다.
            throw invalid();
        }
        return parse(tree);
    }

    /** @throws ApiException 400 VALIDATION_FAILED */
    static RecordPatch parse(JsonNode body) {
        JsonNode root = object(body, FIELDS);
        if (root.isEmpty()) {
            throw invalid();
        }
        Boolean saved = root.has("saved") ? bool(root.get("saved")) : null;
        FieldChange<String> icon = root.has("savedPlaceIconCode") ? new FieldChange<>(icon(root.get("savedPlaceIconCode"))) : null;
        FieldChange<String> memo = root.has("memo") ? new FieldChange<>(InputText.optional(nullableString(root.get("memo")), MEMO_MAX_LENGTH))
                : null;
        VisitStatus visitStatus = root.has("visitStatus") ? visitStatus(root.get("visitStatus")) : null;
        RecordVisibility visibility = root.has("visibility")
                ? RecordVisibility.ofCode(string(root.get("visibility"))).orElseThrow(RecordPatchRequest::invalid) : null;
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
        JsonNode content = object(contentNode, REVIEW_FIELDS);
        FieldChange<BigDecimal> rating = content.has("rating") ? new FieldChange<>(rating(content.get("rating"))) : null;
        FieldChange<String> text = content.has("text")
                ? new FieldChange<>(InputText.optional(nullableString(content.get("text")), REVIEW_TEXT_MAX_LENGTH)) : null;
        FieldChange<List<UUID>> photoIds = content.has("photoIds") ? new FieldChange<>(photoIds(content.get("photoIds"))) : null;
        return new ReviewEdit(expected, new ReviewPatch(rating, text, photoIds));
    }

    private static ExpectedReview expected(JsonNode node) {
        JsonNode expected = object(node, EXPECTED_FIELDS);
        if (!expected.has("id") || !expected.has("version")) {
            throw invalid();
        }
        String version = string(expected.get("version"));
        if (!VERSION.matcher(version).matches()) {
            throw invalid();
        }
        return new ExpectedReview(uuid(expected.get("id")), version);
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

    /** 순서 그대로, 서로 다른 UUID, 최대 10개. null은 받지 않는다(records.yaml ReviewPatch photoIds type: array). */
    private static List<UUID> photoIds(JsonNode node) {
        if (!node.isArray() || node.size() > REVIEW_PHOTOS_MAX) {
            throw invalid();
        }
        List<UUID> ids = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        for (JsonNode item : node) {
            UUID id = uuid(item);
            if (!seen.add(id)) {
                throw invalid();
            }
            ids.add(id);
        }
        return List.copyOf(ids);
    }

    private static String icon(JsonNode node) {
        if (node.isNull()) {
            return null;
        }
        return SavedPlaceIcon.ofCode(string(node)).orElseThrow(RecordPatchRequest::invalid).code();
    }

    private static VisitStatus visitStatus(JsonNode node) {
        if (node.isNull()) {
            return VisitStatus.NONE;
        }
        String code = string(node);
        return switch (code) {
            case "wantToGo" -> VisitStatus.WANT_TO_GO;
            case "visited" -> VisitStatus.VISITED;
            default -> throw invalid();
        };
    }

    /** 객체이고 정한 필드만 있어야 한다. */
    private static JsonNode object(JsonNode node, Set<String> allowed) {
        if (node == null || !node.isObject()) {
            throw invalid();
        }
        for (String name : node.propertyNames()) {
            if (!allowed.contains(name)) {
                throw invalid();
            }
        }
        return node;
    }

    private static boolean bool(JsonNode node) {
        if (!node.isBoolean()) {
            throw invalid();
        }
        return node.booleanValue();
    }

    private static String string(JsonNode node) {
        if (!node.isString()) {
            throw invalid();
        }
        return node.stringValue();
    }

    private static String nullableString(JsonNode node) {
        return node.isNull() ? null : string(node);
    }

    /** 표준 표기(8-4-4-4-12, 36자)만 받는다. UUID.fromString은 "1-1-1-1-1"처럼 짧은 표기도 받아서 길이와 왕복 결과를 함께 본다. */
    private static UUID uuid(JsonNode node) {
        String value = string(node);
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

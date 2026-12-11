package com.plasurf.api.record.controller;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.record.dto.PlaceRecordView;
import com.plasurf.api.record.dto.RecordPatchRequest;
import com.plasurf.api.record.service.MyPlaceRecordService;
import com.plasurf.api.record.service.PlaceRecordWriteService;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** 근거: plasurf-docs design/api/openapi/member/records.yaml getMyPlaceRecord, patchMyPlaceRecord, design/api/places-and-records.md */
@RestController
@RequiredArgsConstructor
public class MyPlaceRecordController {

    private final MyPlaceRecordService myPlaceRecordService;
    private final PlaceRecordWriteService placeRecordWriteService;
    private final JsonMapper jsonMapper;

    /** 본인 기록이라 캐시 금지(records.yaml getMyPlaceRecord Cache-Control PrivateNoStore). */
    @GetMapping(ApiPaths.V1 + "/me/place-records/{placeId}")
    public ResponseEntity<PlaceRecordView> find(MemberPrincipal member, @PathVariable UUID placeId) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(myPlaceRecordService.find(member.profileId(), placeId));
    }

    /**
     * 인자 순서가 검사 순서다: 인증(MemberPrincipal, 401) → 경로 ID와 본문 형식(400). 응답은 본인 기록이라 캐시 금지다.
     * 본문을 바이트로 받아 RecordPatchRequest가 직접 읽는다. 이유: 소수를 BigDecimal로 읽어야 하고, "보내지 않음"과 null을 나눠야 한다
     * (RecordPatchRequest.parse). 오류는 JsonNode로 받던 때(Spring의 본문 읽기 규칙)와 같게 둔다.
     * - Content-Type 없는 빈 본문, JSON 형식의 빈 본문: 400 VALIDATION_FAILED
     * - 그 밖에 JSON 형식(application/json, application/이름+json)이 아니면: 415 UNSUPPORTED_MEDIA_TYPE. 폼 형식은 서블릿이 본문을 먼저 읽어
     *   비어 보여도 415다.
     * - JSON 문법이 아니면: RecordPatchRequest가 400
     * consumes와 필수 @RequestBody를 쓰지 않는 이유: consumes는 Content-Type 없는 빈 본문을 415로, 필수 본문은 폼 형식을 400으로 바꾼다.
     */
    @PatchMapping(ApiPaths.V1 + "/me/place-records/{placeId}")
    public ResponseEntity<PlaceRecordView> patch(MemberPrincipal member, @PathVariable UUID placeId,
            @RequestBody(required = false) byte[] body, @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType)
            throws HttpMediaTypeNotSupportedException {
        boolean empty = body == null || body.length == 0;
        if (!(empty && contentType == null)) {
            requireJson(contentType);
        }
        if (empty) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(placeRecordWriteService.patch(member, placeId, RecordPatchRequest.parse(jsonMapper, body)));
    }

    /**
     * 최상위 타입이 정확히 application이고, 서브타입이 json이거나 와일드카드가 아닌 "이름+json"일 때만 JSON 본문으로 본다.
     * isCompatibleWith를 쓰지 않는 이유: 와일드카드(*\/*, application/*)도 맞다고 보고, 접미사만 보면 text/example+json도 통과했다
     * (PR #66 3차 리뷰). MediaType은 타입과 서브타입을 소문자로 바꿔 두어 대소문자는 따로 보지 않는다.
     */
    private static boolean isJson(MediaType type) {
        if (!"application".equals(type.getType()) || type.isWildcardSubtype()) {
            return false;
        }
        String subtype = type.getSubtype();
        return subtype.equals("json") || (subtype.endsWith("+json") && subtype.length() > "+json".length());
    }

    private static void requireJson(String contentType) throws HttpMediaTypeNotSupportedException {
        MediaType type;
        try {
            type = contentType == null ? null : MediaType.parseMediaType(contentType);
        } catch (InvalidMediaTypeException e) {
            type = null;
        }
        if (type == null || !isJson(type)) {
            throw new HttpMediaTypeNotSupportedException("JSON 본문만 받는다");
        }
    }
}

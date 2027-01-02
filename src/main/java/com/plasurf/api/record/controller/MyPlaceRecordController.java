package com.plasurf.api.record.controller;

import com.plasurf.api.common.json.JsonBody;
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
     * (RecordPatchRequest.parse). Content-Type과 빈 본문의 오류는 JsonBody.require를 따른다.
     */
    @PatchMapping(ApiPaths.V1 + "/me/place-records/{placeId}")
    public ResponseEntity<PlaceRecordView> patch(MemberPrincipal member, @PathVariable UUID placeId,
            @RequestBody(required = false) byte[] body, @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType)
            throws HttpMediaTypeNotSupportedException {
        JsonBody.require(body, contentType);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(placeRecordWriteService.patch(member, placeId, RecordPatchRequest.parse(jsonMapper, body)));
    }
}

package com.plasurf.api.record.controller;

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
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/** 근거: plasurf-docs design/api/openapi/member/records.yaml getMyPlaceRecord, patchMyPlaceRecord, design/api/places-and-records.md */
@RestController
@RequiredArgsConstructor
public class MyPlaceRecordController {

    private final MyPlaceRecordService myPlaceRecordService;
    private final PlaceRecordWriteService placeRecordWriteService;

    /** 본인 기록이라 캐시 금지(records.yaml getMyPlaceRecord Cache-Control PrivateNoStore). */
    @GetMapping(ApiPaths.V1 + "/me/place-records/{placeId}")
    public ResponseEntity<PlaceRecordView> find(MemberPrincipal member, @PathVariable UUID placeId) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(myPlaceRecordService.find(member.profileId(), placeId));
    }

    /**
     * 인자 순서가 검사 순서다: 인증(MemberPrincipal, 401) → 경로 ID와 본문 형식(400). 본문을 JSON 트리로 받는 이유는 RecordPatchRequest에 있다.
     * JSON이 아니거나 비었으면 공통 처리기가 400 VALIDATION_FAILED로 답한다. 응답은 본인 기록이라 캐시 금지다.
     */
    @PatchMapping(ApiPaths.V1 + "/me/place-records/{placeId}")
    public ResponseEntity<PlaceRecordView> patch(MemberPrincipal member, @PathVariable UUID placeId, @RequestBody JsonNode body) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(placeRecordWriteService.patch(member.profileId(), placeId, RecordPatchRequest.parse(body)));
    }
}

package com.plasurf.api.record.controller;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.record.dto.PlaceDetailResponse;
import com.plasurf.api.record.service.PlaceDetailService;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * 장소 상세. place 패키지가 아니라 record에 두는 이유는 PlaceDetailPartsService 주석에 있다.
 * 근거: plasurf-docs design/api/openapi/member/places.yaml getPlace, design/api/places-and-records.md "장소 상세 조회"
 */
@RestController
@RequiredArgsConstructor
public class PlaceDetailController {

    private final PlaceDetailService placeDetailService;
    private final MemberPrincipalResolver memberPrincipalResolver;

    /**
     * 공용(security: {} 또는 memberBearer). Authorization 헤더가 없을 때만 비회원이고, 헤더가 있으면 회원 요청과 같이 검증한다
     * (PlaceOptionsController와 같은 방식: 401, 삭제된 프로필은 409).
     * 경로 ID를 문자열로 받아 인증 뒤에 읽는 이유: 회원 API와 같이 토큰 오류(401)를 경로 형식 오류(400)보다 먼저 답한다.
     * 응답은 요청 주체마다 달라서 캐시 금지다(places.yaml getPlace의 200 Cache-Control PrivateNoStore).
     */
    @GetMapping(ApiPaths.V1 + "/places/{placeId}")
    public ResponseEntity<PlaceDetailResponse> find(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @PathVariable String placeId) {
        UUID viewer = authorization == null ? null : memberPrincipalResolver.resolve(authorization).profileId();
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(placeDetailService.find(viewer, parseId(placeId)));
    }

    /** Spring의 경로 UUID 변환과 같은 UUID.fromString 기준이다. */
    private static UUID parseId(String value) {
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
    }
}

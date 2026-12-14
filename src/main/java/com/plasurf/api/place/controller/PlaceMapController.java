package com.plasurf.api.place.controller;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.place.dto.MapPlacesResponse;
import com.plasurf.api.place.entity.MapArea;
import com.plasurf.api.place.entity.MapLimit;
import com.plasurf.api.place.entity.MapScope;
import com.plasurf.api.place.entity.PlaceSearchFilter;
import com.plasurf.api.place.service.PlaceMapService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/places.yaml listMapPlaces, design/api/places-and-records.md "지도 안의 장소 조회" */
@RestController
@RequiredArgsConstructor
public class PlaceMapController {

    private final PlaceMapService placeMapService;
    private final MemberPrincipalResolver memberPrincipalResolver;

    /**
     * 공용이고 scope=following만 회원이다. Authorization 헤더가 있으면 회원 요청과 같이 검증한다(PlaceDetailController와 같은 방식).
     * 검사 순서: 인증(401) → scope → 비회원의 following(401) → limit, 경계와 중심, q(400). 400은 모두 VALIDATION_FAILED라 그 안의
     * 순서는 응답에 드러나지 않는다. 응답은 요청 주체마다 달라서 캐시 금지다.
     */
    @GetMapping(ApiPaths.V1 + "/places/map")
    public ResponseEntity<MapPlacesResponse> find(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            HttpServletRequest request) {
        UUID viewer = authorization == null ? null : memberPrincipalResolver.resolve(authorization).profileId();
        MapScope scope = MapScope.parse(QueryParams.single(request, "scope"));
        if (scope == MapScope.FOLLOWING && viewer == null) {
            throw new ApiException(ErrorCode.AUTHENTICATION_REQUIRED);
        }
        MapLimit limit = MapLimit.parse(QueryParams.single(request, "limit"));
        MapArea area = MapArea.parse(QueryParams.single(request, "south"), QueryParams.single(request, "west"),
                QueryParams.single(request, "north"), QueryParams.single(request, "east"),
                QueryParams.single(request, "centerLatitude"), QueryParams.single(request, "centerLongitude"));
        PlaceSearchFilter filter = PlaceSearchFilter.parse(QueryParams.single(request, "q"), QueryParams.single(request, "categoryCode"));
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(placeMapService.find(viewer, area, scope, filter, limit));
    }
}

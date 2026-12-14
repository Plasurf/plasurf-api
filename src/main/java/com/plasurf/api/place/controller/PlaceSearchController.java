package com.plasurf.api.place.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.place.dto.PlacePageResponse;
import com.plasurf.api.place.entity.PlaceSearchFilter;
import com.plasurf.api.place.service.PlaceSearchService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/places.yaml searchPlaces, design/api/places-and-records.md "장소 검색" */
@RestController
@RequiredArgsConstructor
public class PlaceSearchController {

    private final PlaceSearchService placeSearchService;
    private final MemberPrincipalResolver memberPrincipalResolver;

    /**
     * 공용. Authorization 헤더가 없을 때만 비회원이고, 헤더가 있으면 회원 요청과 같이 검증한다(PlaceDetailController와 같은 방식).
     * 검사 순서: 인증(401) → limit → 조회 조건(q, categoryCode) → cursor. 처음 어긋난 것을 반환한다.
     * 쿼리를 원문 값 목록으로 읽는 이유는 QueryParams 주석에 있다. 응답은 요청 주체마다 달라서 캐시 금지다.
     */
    @GetMapping(ApiPaths.V1 + "/places")
    public ResponseEntity<PlacePageResponse> search(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            HttpServletRequest request) {
        UUID viewer = authorization == null ? null : memberPrincipalResolver.resolve(authorization).profileId();
        PageLimit limit = PageLimit.parse(QueryParams.single(request, "limit"));
        PlaceSearchFilter filter = PlaceSearchFilter.parse(QueryParams.single(request, "q"), QueryParams.single(request, "categoryCode"))
                .requireAny();
        String cursor = QueryParams.single(request, "cursor");
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(placeSearchService.search(viewer, filter, cursor, limit));
    }
}

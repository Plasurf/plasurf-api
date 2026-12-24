package com.plasurf.api.feed.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.feed.service.PlaceRecommendationService;
import com.plasurf.api.place.dto.PlacePageResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/posts-and-feeds.yaml listRecommendedPlaces */
@RestController
@RequiredArgsConstructor
public class PlaceRecommendationController {

    private final PlaceRecommendationService placeRecommendationService;
    private final MemberPrincipalResolver memberPrincipalResolver;

    /**
     * 공용. Authorization 헤더가 없을 때만 비회원이고, 헤더가 있으면 회원 요청과 같이 검증한다(PlaceSearchController와 같은 방식).
     * 검사 순서: 인증(401) → limit → cursor. 비회원도 limit과 cursor를 검사한다. 응답은 요청 주체마다 달라서 캐시 금지다.
     */
    @GetMapping(ApiPaths.V1 + "/discovery/places")
    public ResponseEntity<PlacePageResponse> list(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            HttpServletRequest request) {
        UUID viewer = authorization == null ? null : memberPrincipalResolver.resolve(authorization).profileId();
        PageLimit limit = PageLimit.parse(QueryParams.single(request, "limit"));
        String cursor = QueryParams.single(request, "cursor");
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(placeRecommendationService.list(viewer, cursor, limit));
    }
}

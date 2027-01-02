package com.plasurf.api.feed.controller;

import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.feed.dto.MapHighlightsResponse;
import com.plasurf.api.feed.service.MapHighlightService;
import com.plasurf.api.place.entity.MapArea;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/posts-and-feeds.yaml listMapHighlights */
@RestController
@RequiredArgsConstructor
public class MapHighlightController {

    private final MapHighlightService mapHighlightService;
    private final MemberPrincipalResolver memberPrincipalResolver;

    /**
     * 공용. Authorization 헤더가 있으면 회원 요청과 같이 검증한다(PlaceDetailController와 같은 방식). 인증(401)이 경계 오류(400)보다
     * 먼저다. 응답은 요청 주체마다 달라서 캐시 금지다.
     */
    @GetMapping(ApiPaths.V1 + "/discovery/map-highlights")
    public ResponseEntity<MapHighlightsResponse> find(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            HttpServletRequest request) {
        UUID viewer = authorization == null ? null : memberPrincipalResolver.resolve(authorization).profileId();
        MapArea area = MapArea.parse(QueryParams.single(request, "south"), QueryParams.single(request, "west"),
                QueryParams.single(request, "north"), QueryParams.single(request, "east"), null, null);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(mapHighlightService.find(viewer, area));
    }
}

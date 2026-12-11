package com.plasurf.api.record.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.record.repository.PlaceSaverQuery.Scope;
import com.plasurf.api.record.service.PlaceSaverService;
import com.plasurf.api.social.dto.ProfilePageResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/places-and-records.md "장소를 저장한 프로필 조회", openapi member/places.yaml listPlaceSavers */
@RestController
@RequiredArgsConstructor
public class PlaceSaversController {

    private final PlaceSaverService placeSaverService;

    /**
     * 검사 순서: 인증(401) → limit → 조회 조건(scope) → cursor → 장소(404)(문서). 같은 쿼리를 여러 번 보내면 400(QueryParams).
     * 경로의 장소 ID 형식 오류는 인증 다음 Spring의 변환이 400으로 답한다. 응답은 열람자마다 달라 캐시 금지다.
     */
    @GetMapping(ApiPaths.V1 + "/places/{placeId}/savers")
    public ResponseEntity<ProfilePageResponse> list(MemberPrincipal member, @PathVariable UUID placeId, HttpServletRequest request) {
        PageLimit limit = PageLimit.parse(QueryParams.single(request, "limit"));
        Scope scope = PlaceSaverService.parseScope(QueryParams.single(request, "scope"));
        String cursor = QueryParams.single(request, "cursor");
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(placeSaverService.list(member.profileId(), placeId, scope, cursor, limit));
    }
}

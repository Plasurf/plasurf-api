package com.plasurf.api.social.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.profile.dto.ProfilePageResponse;
import com.plasurf.api.social.entity.ConnectionDirection;
import com.plasurf.api.social.service.ProfileConnectionService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/profiles.yaml listProfileConnections, design/api/profiles.md "팔로워와 팔로잉 목록 조회" */
@RestController
@RequiredArgsConstructor
public class ProfileConnectionsController {

    private final ProfileConnectionService profileConnectionService;

    /**
     * 검사 순서: 인증(401) → limit → direction → cursor → 프로필(404) → 열람 권한(403)(문서). 같은 쿼리를 여러 번 보내면 400(QueryParams).
     * 열람 범위에 따라 달라지는 응답이라 캐시 금지다.
     */
    @GetMapping(ApiPaths.V1 + "/profiles/{profileId}/connections")
    public ResponseEntity<ProfilePageResponse> list(MemberPrincipal member, @PathVariable UUID profileId, HttpServletRequest request) {
        PageLimit limit = PageLimit.parse(QueryParams.single(request, "limit"));
        ConnectionDirection direction = ConnectionDirection.parse(QueryParams.single(request, "direction"));
        String cursor = QueryParams.single(request, "cursor");
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(profileConnectionService.list(member.profileId(), profileId, direction, cursor, limit));
    }
}

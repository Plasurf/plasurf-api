package com.plasurf.api.record.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.record.dto.ProfileSavedPlacePageResponse;
import com.plasurf.api.record.entity.MyPlaceRecordFilter;
import com.plasurf.api.record.service.ProfileSavedPlacesService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/profiles.yaml listProfileSavedPlaces, design/api/profiles.md "프로필이 저장한 장소 조회" */
@RestController
@RequiredArgsConstructor
public class ProfileSavedPlacesController {

    private final ProfileSavedPlacesService profileSavedPlacesService;

    /**
     * 검사 순서: 인증(401) → limit → q → cursor → 프로필(404) → 열람 권한(403)(문서). 같은 쿼리를 여러 번 보내면 400(QueryParams).
     * 열람자마다 결과가 달라 캐시 금지다.
     */
    @GetMapping(ApiPaths.V1 + "/profiles/{profileId}/saved-places")
    public ResponseEntity<ProfileSavedPlacePageResponse> list(MemberPrincipal member, @PathVariable UUID profileId,
            HttpServletRequest request) {
        PageLimit limit = PageLimit.parse(QueryParams.single(request, "limit"));
        String placeName = MyPlaceRecordFilter.placeNameOf(QueryParams.single(request, "q"));
        String cursor = QueryParams.single(request, "cursor");
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(profileSavedPlacesService.list(member.profileId(), profileId, placeName, cursor, limit));
    }
}

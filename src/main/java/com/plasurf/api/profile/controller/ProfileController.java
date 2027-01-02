package com.plasurf.api.profile.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.profile.dto.ProfilePageResponse;
import com.plasurf.api.profile.dto.ProfileView;
import com.plasurf.api.profile.entity.UsernameQuery;
import com.plasurf.api.profile.service.ProfileSearchService;
import com.plasurf.api.profile.service.ProfileViewService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근거: plasurf-docs design/api/openapi/member/profiles.yaml getProfile, searchProfiles, design/api/profiles.md "다른 프로필 조회", "프로필 검색",
 *       design/api/places-and-records.md "프로필 사진 열람", openapi member/images.yaml getProfilePhoto
 */
@RestController
@RequiredArgsConstructor
public class ProfileController {

    private final ProfileViewService profileViewService;
    private final ProfileSearchService profileSearchService;

    /**
     * 검사 순서(profiles.md "프로필 검색"): 인증(401) → limit → q → cursor. 같은 쿼리를 여러 번 보내면 400(QueryParams).
     * 열람자마다 결과가 달라 캐시 금지다.
     */
    @GetMapping(ApiPaths.V1 + "/profiles")
    public ResponseEntity<ProfilePageResponse> search(MemberPrincipal member, HttpServletRequest request) {
        PageLimit limit = PageLimit.parse(QueryParams.single(request, "limit"));
        UsernameQuery query = UsernameQuery.parse(QueryParams.single(request, "q"));
        String cursor = QueryParams.single(request, "cursor");
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(profileSearchService.search(member.profileId(), query, cursor, limit));
    }

    /**
     * 회원 권한: MemberPrincipal 인자(MemberPrincipalResolver)가 토큰, 계정, 토큰 프로필을 확인한다(401, 토큰 프로필이 삭제됐으면 409).
     * 인자 순서상 인증 확인이 경로 ID 형식 확인(400 VALIDATION_FAILED)보다 먼저다.
     * 열람 범위에 따라 달라지는 응답이라 캐시 금지(getProfile Cache-Control PrivateNoStore).
     */
    @GetMapping(ApiPaths.V1 + "/profiles/{profileId}")
    public ResponseEntity<ProfileView> find(MemberPrincipal member, @PathVariable UUID profileId) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(profileViewService.find(member.profileId(), profileId));
    }

    @GetMapping(ApiPaths.V1 + "/profiles/{profileId}/photo/{mediaId}")
    public ResponseEntity<Void> photo(MemberPrincipal member, @PathVariable UUID profileId, @PathVariable UUID mediaId) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.LOCATION, profileViewService.photoUrl(member.accountId(), profileId, mediaId))
                .build();
    }
}

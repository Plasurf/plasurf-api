package com.plasurf.api.profile.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.profile.dto.ProfileRecommendationPageResponse;
import com.plasurf.api.profile.service.ProfileRecommendationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/profiles.yaml listRecommendedProfiles, design/api/profiles.md "추천 프로필 조회" */
@RestController
@RequiredArgsConstructor
public class ProfileRecommendationController {

    private final ProfileRecommendationService profileRecommendationService;

    /**
     * 회원 권한: MemberPrincipal 인자(MemberPrincipalResolver)가 토큰, 계정, 토큰 프로필을 확인한다(401, 토큰 프로필이 삭제됐으면 409).
     * 인자 순서상 인증 확인이 먼저라 토큰이 없으면 limit, cursor가 잘못돼도 401이다. limit 오류(400 VALIDATION_FAILED)를 cursor 오류보다
     * 먼저 본다(홈 피드, 알림 목록과 같다). 열람자마다 다른 응답이라 캐시 금지(profiles.yaml listRecommendedProfiles Cache-Control PrivateNoStore).
     */
    @GetMapping(ApiPaths.V1 + "/discovery/profiles")
    public ResponseEntity<ProfileRecommendationPageResponse> list(MemberPrincipal member,
            @RequestParam(required = false) String cursor, @RequestParam(required = false) String limit) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(profileRecommendationService.list(member.profileId(), cursor, PageLimit.parse(limit)));
    }
}

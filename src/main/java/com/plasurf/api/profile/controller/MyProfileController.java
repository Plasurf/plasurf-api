package com.plasurf.api.profile.controller;

import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.profile.dto.MyProfileResponse;
import com.plasurf.api.profile.service.MyProfileService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/profiles.yaml getMyProfile, design/api/profiles.md "내 프로필 조회" */
@RestController
@RequiredArgsConstructor
public class MyProfileController {

    private final MyProfileService myProfileService;

    /**
     * 회원 권한: MemberPrincipal 인자(MemberPrincipalResolver)가 토큰, 계정, 토큰 프로필을 확인한다(401, 토큰 프로필이 삭제됐으면 409).
     * 인증 응답이라 캐시 금지(README "기본 주소와 인증").
     */
    @GetMapping(ApiPaths.V1 + "/me/profile")
    ResponseEntity<MyProfileResponse> find(MemberPrincipal member) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(myProfileService.find(member.profileId()));
    }
}

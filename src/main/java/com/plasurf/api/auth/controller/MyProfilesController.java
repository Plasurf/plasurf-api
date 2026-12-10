package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.MyProfilesResponse;
import com.plasurf.api.auth.service.MyProfilesService;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/profiles.yaml listMyProfiles, design/api/authentication.md "내 계정의 프로필 목록 조회" */
@RestController
@RequiredArgsConstructor
public class MyProfilesController {

    private final MyProfilesService myProfilesService;

    /**
     * 회원 권한: MemberPrincipal 인자(MemberPrincipalResolver)가 토큰, 계정, 토큰 프로필을 확인한다(401, 토큰 프로필이 삭제됐으면 409).
     * 인증 응답이라 캐시 금지(README "기본 주소와 인증").
     */
    @GetMapping(ApiPaths.V1 + "/me/profiles")
    public ResponseEntity<MyProfilesResponse> list(MemberPrincipal member) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(myProfilesService.list(member.accountId()));
    }
}

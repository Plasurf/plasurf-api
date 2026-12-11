package com.plasurf.api.profile.controller;

import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.profile.dto.ProfileView;
import com.plasurf.api.profile.service.ProfileViewService;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/profiles.yaml getProfile, design/api/profiles.md "다른 프로필 조회" */
@RestController
@RequiredArgsConstructor
public class ProfileController {

    private final ProfileViewService profileViewService;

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
}

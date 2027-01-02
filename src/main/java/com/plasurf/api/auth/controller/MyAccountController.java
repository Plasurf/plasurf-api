package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.MyAccountResponse;
import com.plasurf.api.auth.service.MyAccountService;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/authentication.yaml getMyAccount, design/api/authentication.md "내 계정 조회" */
@RestController
@RequiredArgsConstructor
public class MyAccountController {

    private final MyAccountService myAccountService;

    /** 회원 권한: MemberPrincipal 인자(MemberPrincipalResolver)가 토큰, 계정, 프로필을 확인한다. 인증 응답이라 캐시 금지(README "기본 주소와 인증"). */
    @GetMapping(ApiPaths.V1 + "/me/account")
    ResponseEntity<MyAccountResponse> find(MemberPrincipal member) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(myAccountService.find(member.accountId(), member.profileId()));
    }
}

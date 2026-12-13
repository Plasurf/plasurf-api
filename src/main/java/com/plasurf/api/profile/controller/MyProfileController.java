package com.plasurf.api.profile.controller;

import com.plasurf.api.common.json.JsonBody;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.profile.dto.MyProfileResponse;
import com.plasurf.api.profile.dto.ProfileWriteRequest;
import com.plasurf.api.profile.service.MyProfileService;
import com.plasurf.api.profile.service.ProfileWriteService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

/** 근거: plasurf-docs design/api/openapi/member/profiles.yaml getMyProfile, updateMyProfile, createProfile, setDefaultProfile, design/api/profiles.md */
@RestController
@RequiredArgsConstructor
public class MyProfileController {

    private final MyProfileService myProfileService;
    private final ProfileWriteService profileWriteService;
    private final JsonMapper jsonMapper;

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

    /** 검사 순서: 인증(401, 409) → 본문 형식(400) → 이후는 ProfileWriteService.update. 본문을 바이트로 받는 이유는 JsonBody에 있다. */
    @PatchMapping(ApiPaths.V1 + "/me/profile")
    ResponseEntity<MyProfileResponse> update(MemberPrincipal member, @RequestBody(required = false) byte[] body,
            @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType) throws HttpMediaTypeNotSupportedException {
        JsonBody.require(body, contentType);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(profileWriteService.update(member, ProfileWriteRequest.parseUpdate(jsonMapper, body)));
    }

    @PostMapping(ApiPaths.V1 + "/me/profiles")
    ResponseEntity<MyProfileResponse> create(MemberPrincipal member, @RequestBody(required = false) byte[] body,
            @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType) throws HttpMediaTypeNotSupportedException {
        JsonBody.require(body, contentType);
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(profileWriteService.create(member, ProfileWriteRequest.parseCreate(jsonMapper, body)));
    }

    @PutMapping(ApiPaths.V1 + "/me/default-profile")
    ResponseEntity<Void> changeDefault(MemberPrincipal member, @RequestBody(required = false) byte[] body,
            @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType) throws HttpMediaTypeNotSupportedException {
        JsonBody.require(body, contentType);
        profileWriteService.changeDefault(member, ProfileWriteRequest.parseDefault(jsonMapper, body));
        return ResponseEntity.noContent()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .build();
    }
}

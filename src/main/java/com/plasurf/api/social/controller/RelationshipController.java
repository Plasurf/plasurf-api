package com.plasurf.api.social.controller;

import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.social.dto.FollowResultResponse;
import com.plasurf.api.social.dto.ProfileRelationshipResponse;
import com.plasurf.api.social.service.FollowService;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근거: plasurf-docs design/api/openapi/member/social.yaml getProfileRelationship, followProfile, unfollowProfile,
 *       design/api/social.md "프로필 관계 상태 조회", "팔로우 시작 또는 요청", "팔로우 해제", "관계 상태와 요청 처리"
 *
 * 회원 권한: MemberPrincipal 인자(MemberPrincipalResolver)가 토큰, 계정, 토큰 프로필을 확인한다(401, 토큰 프로필이 삭제됐으면 409).
 * 인자 순서상 인증 확인이 경로 ID 형식 확인(400 VALIDATION_FAILED)보다 먼저다.
 * Bearer로 인증하는 요청이라 출처 검증을 하지 않는다(design/api/README.md: 출처 검증은 로그인, 가입, OAuth 시작과 쿠키를 쓰는 상태 변경).
 * 현재 프로필에 따라 달라지는 응답이라 캐시 금지(social.yaml 각 응답 Cache-Control PrivateNoStore).
 */
@RestController
@RequiredArgsConstructor
public class RelationshipController {

    private final FollowService followService;

    @GetMapping(ApiPaths.V1 + "/profiles/{profileId}/relationship")
    public ResponseEntity<ProfileRelationshipResponse> relationship(MemberPrincipal member, @PathVariable UUID profileId) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(followService.relationship(member.profileId(), profileId));
    }

    /** 본문 없음. 보내도 읽지 않는다. */
    @PutMapping(ApiPaths.V1 + "/me/follows/{profileId}")
    public ResponseEntity<FollowResultResponse> follow(MemberPrincipal member, @PathVariable UUID profileId) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(followService.follow(member.profileId(), profileId));
    }

    @DeleteMapping(ApiPaths.V1 + "/me/follows/{profileId}")
    public ResponseEntity<Void> unfollow(MemberPrincipal member, @PathVariable UUID profileId) {
        followService.unfollow(member.profileId(), profileId);
        return ResponseEntity.noContent()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .build();
    }
}

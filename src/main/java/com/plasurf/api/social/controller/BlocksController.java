package com.plasurf.api.social.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.profile.dto.ProfilePageResponse;
import com.plasurf.api.social.service.BlockService;
import jakarta.servlet.http.HttpServletRequest;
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
 * 근거: plasurf-docs design/api/openapi/member/social.yaml listBlockedProfiles, blockProfile, unblockProfile,
 *       design/api/social.md "차단한 프로필 목록 조회", "프로필 차단", "프로필 차단 해제", "목록"
 *
 * 회원 권한, 출처 검증, 캐시 금지는 RelationshipController와 같다.
 */
@RestController
@RequiredArgsConstructor
public class BlocksController {

    private final BlockService blockService;

    /** 검사 순서: 인증(401) → limit → cursor. 같은 쿼리를 여러 번 보내면 400 VALIDATION_FAILED(QueryParams). */
    @GetMapping(ApiPaths.V1 + "/me/blocks")
    public ResponseEntity<ProfilePageResponse> list(MemberPrincipal member, HttpServletRequest request) {
        PageLimit limit = PageLimit.parse(QueryParams.single(request, "limit"));
        String cursor = QueryParams.single(request, "cursor");
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(blockService.list(member.profileId(), cursor, limit));
    }

    @PutMapping(ApiPaths.V1 + "/me/blocks/{profileId}")
    public ResponseEntity<Void> block(MemberPrincipal member, @PathVariable UUID profileId) {
        blockService.block(member.profileId(), profileId);
        return noContent();
    }

    @DeleteMapping(ApiPaths.V1 + "/me/blocks/{profileId}")
    public ResponseEntity<Void> unblock(MemberPrincipal member, @PathVariable UUID profileId) {
        blockService.unblock(member.profileId(), profileId);
        return noContent();
    }

    private static ResponseEntity<Void> noContent() {
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE).build();
    }
}

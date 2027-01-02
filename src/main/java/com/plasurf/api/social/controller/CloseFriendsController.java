package com.plasurf.api.social.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.profile.dto.ProfilePageResponse;
import com.plasurf.api.social.service.CloseFriendService;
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
 * 근거: plasurf-docs design/api/openapi/member/social.yaml listCloseFriends, setCloseFriend, removeCloseFriend,
 *       design/api/social.md "친한 친구 목록 조회", "친한 친구 지정", "친한 친구 해제", "목록"
 *
 * 회원 권한, 출처 검증, 캐시 금지는 RelationshipController와 같다.
 */
@RestController
@RequiredArgsConstructor
public class CloseFriendsController {

    private final CloseFriendService closeFriendService;

    /** 검사 순서: 인증(401) → limit → cursor. 같은 쿼리를 여러 번 보내면 400 VALIDATION_FAILED(QueryParams). */
    @GetMapping(ApiPaths.V1 + "/me/close-friends")
    public ResponseEntity<ProfilePageResponse> list(MemberPrincipal member, HttpServletRequest request) {
        PageLimit limit = PageLimit.parse(QueryParams.single(request, "limit"));
        String cursor = QueryParams.single(request, "cursor");
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(closeFriendService.list(member.profileId(), cursor, limit));
    }

    @PutMapping(ApiPaths.V1 + "/me/close-friends/{profileId}")
    public ResponseEntity<Void> designate(MemberPrincipal member, @PathVariable UUID profileId) {
        closeFriendService.designate(member.profileId(), profileId);
        return noContent();
    }

    @DeleteMapping(ApiPaths.V1 + "/me/close-friends/{profileId}")
    public ResponseEntity<Void> remove(MemberPrincipal member, @PathVariable UUID profileId) {
        closeFriendService.remove(member.profileId(), profileId);
        return noContent();
    }

    private static ResponseEntity<Void> noContent() {
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE).build();
    }
}

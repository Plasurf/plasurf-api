package com.plasurf.api.social.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.QueryParams;
import com.plasurf.api.social.dto.FollowRequestDecisionRequest;
import com.plasurf.api.social.dto.FollowRequestPageResponse;
import com.plasurf.api.social.dto.FollowRequestResponse;
import com.plasurf.api.social.entity.FollowDecision;
import com.plasurf.api.social.entity.FollowRequestDirection;
import com.plasurf.api.social.service.FollowRequestService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근거: plasurf-docs design/api/openapi/member/social.yaml listFollowRequests, decideFollowRequest,
 *       design/api/social.md "팔로우 요청 목록 조회", "팔로우 요청 승인·거절·취소", "목록"
 *
 * 회원 권한과 캐시 금지는 RelationshipController와 같다.
 */
@RestController
@RequiredArgsConstructor
public class FollowRequestsController {

    private final FollowRequestService followRequestService;

    /**
     * 검사 순서(social.md "목록", plasurf-docs PR #18): 인증(401) → limit → direction → cursor. 처음 어긋난 것을 반환한다.
     * 같은 쿼리를 여러 번 보내면 그 쿼리 차례에서 400 VALIDATION_FAILED다. 내 장소 기록 목록과 같이 원문 값 목록으로 읽는다(QueryParams).
     * 커서 범위가 direction에 달려 있어 direction을 먼저 확정한다.
     */
    @GetMapping(ApiPaths.V1 + "/me/follow-requests")
    public ResponseEntity<FollowRequestPageResponse> list(MemberPrincipal member, HttpServletRequest request) {
        PageLimit limit = PageLimit.parse(QueryParams.single(request, "limit"));
        FollowRequestDirection direction = FollowRequestDirection.parse(QueryParams.single(request, "direction"));
        String cursor = QueryParams.single(request, "cursor");
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(followRequestService.list(member.profileId(), direction, cursor, limit));
    }

    /** 확인 순서: 인증(401) → 경로 ID 형식, 본문(400 VALIDATION_FAILED) → 요청과 권한(FollowRequestService.decide). */
    @PostMapping(ApiPaths.V1 + "/me/follow-requests/{requestId}/decisions")
    public ResponseEntity<FollowRequestResponse> decide(MemberPrincipal member, @PathVariable UUID requestId,
            @Valid @RequestBody FollowRequestDecisionRequest body) {
        FollowDecision decision = FollowDecision.parse(body.decision());
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(followRequestService.decide(member.profileId(), requestId, decision));
    }
}

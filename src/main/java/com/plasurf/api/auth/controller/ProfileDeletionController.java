package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.EmailChallengeResponse;
import com.plasurf.api.auth.dto.ProfileDeletionRequest;
import com.plasurf.api.auth.service.ProfileDeletionChallengeService;
import com.plasurf.api.auth.service.ProfileDeletionService;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import jakarta.validation.Valid;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근거: plasurf-docs design/api/openapi/member/profiles.yaml sendProfileDeletionCode, confirmProfileDeletion,
 *       design/api/profiles.md "프로필 삭제 코드 발송", "프로필 삭제"
 * 경로는 프로필이지만 이메일 인증과 로그인 세션을 다뤄 auth에 둔다. profile에 두면 auth와 profile이 서로 의존한다(ArchitectureTest).
 */
@RestController
@RequiredArgsConstructor
public class ProfileDeletionController {

    private final ProfileDeletionChallengeService profileDeletionChallengeService;
    private final ProfileDeletionService profileDeletionService;

    /** 본문은 받지 않는다. 받는 주소는 계정의 등록 이메일이다(문서). 인증 응답이라 캐시 금지(README "기본 주소와 인증"). */
    @PostMapping(ApiPaths.V1 + "/me/profiles/{profileId}/deletion/email-challenges")
    ResponseEntity<EmailChallengeResponse> sendEmailChallenge(MemberPrincipal member, @PathVariable UUID profileId) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(profileDeletionChallengeService.send(member, profileId));
    }

    /**
     * 인자 순서대로 확인해 토큰 인증(401, 409)이 본문 형식(400)보다 먼저다(문서의 검사 순서).
     * 시작 세션이 아직 유효한지(401)는 본문 다음이다. 세션 행을 잠근 트랜잭션에서 확인해야 로그아웃과 겹쳐도 어긋나지 않는다.
     */
    @PostMapping(ApiPaths.V1 + "/me/profiles/{profileId}/deletion")
    ResponseEntity<Void> delete(MemberPrincipal member, @PathVariable UUID profileId, @Valid @RequestBody ProfileDeletionRequest request) {
        profileDeletionService.delete(member, profileId, request);
        return ResponseEntity.noContent()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .build();
    }
}

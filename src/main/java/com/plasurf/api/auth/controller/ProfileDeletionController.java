package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.EmailChallengeResponse;
import com.plasurf.api.auth.service.ProfileDeletionChallengeService;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근거: plasurf-docs design/api/openapi/member/profiles.yaml sendProfileDeletionCode, design/api/profiles.md "프로필 삭제 코드 발송"
 * 경로는 프로필이지만 이메일 인증과 로그인 세션을 다뤄 auth에 둔다. profile에 두면 auth와 profile이 서로 의존한다(ArchitectureTest).
 */
@RestController
@RequiredArgsConstructor
public class ProfileDeletionController {

    private final ProfileDeletionChallengeService profileDeletionChallengeService;

    /** 본문은 받지 않는다. 받는 주소는 계정의 등록 이메일이다(문서). 인증 응답이라 캐시 금지(README "기본 주소와 인증"). */
    @PostMapping(ApiPaths.V1 + "/me/profiles/{profileId}/deletion/email-challenges")
    ResponseEntity<EmailChallengeResponse> sendEmailChallenge(MemberPrincipal member, @PathVariable UUID profileId) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(profileDeletionChallengeService.send(member, profileId));
    }
}

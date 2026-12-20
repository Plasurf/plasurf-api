package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.EmailChallengeResponse;
import com.plasurf.api.auth.service.WithdrawalChallengeService;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근거: plasurf-docs design/api/openapi/member/account-recovery.yaml sendWithdrawalCode,
 *       design/api/authentication.md "계정 탈퇴 예약 코드 발송"
 * 출처 검증은 하지 않는다: 쿠키가 아니라 Authorization 헤더로 인증한다(MemberSessionController.switchProfile과 같다).
 */
@RestController
@RequestMapping(ApiPaths.V1 + "/me/account/withdrawal")
@RequiredArgsConstructor
public class WithdrawalController {

    private final WithdrawalChallengeService withdrawalChallengeService;

    /** 본문은 받지 않는다. 받는 주소는 계정의 등록 이메일이다(문서). */
    @PostMapping("/email-challenges")
    ResponseEntity<EmailChallengeResponse> sendEmailChallenge(MemberPrincipal member) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(withdrawalChallengeService.send(member));
    }
}

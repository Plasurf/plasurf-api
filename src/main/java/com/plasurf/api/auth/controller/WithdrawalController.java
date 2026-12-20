package com.plasurf.api.auth.controller;

import com.plasurf.api.auth.dto.EmailChallengeResponse;
import com.plasurf.api.auth.dto.WithdrawalRequest;
import com.plasurf.api.auth.dto.WithdrawalStatusResponse;
import com.plasurf.api.auth.service.WithdrawalChallengeService;
import com.plasurf.api.auth.service.WithdrawalService;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import jakarta.validation.Valid;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근거: plasurf-docs design/api/openapi/member/account-recovery.yaml sendWithdrawalCode, scheduleWithdrawal,
 *       design/api/authentication.md "계정 탈퇴 예약 코드 발송", "계정 탈퇴 예약"
 * 출처 검증은 하지 않는다: 쿠키가 아니라 Authorization 헤더로 인증한다(MemberSessionController.switchProfile과 같다).
 */
@RestController
@RequestMapping(ApiPaths.V1 + "/me/account/withdrawal")
@RequiredArgsConstructor
public class WithdrawalController {

    private final WithdrawalChallengeService withdrawalChallengeService;
    private final WithdrawalService withdrawalService;

    /** 본문은 받지 않는다. 받는 주소는 계정의 등록 이메일이다(문서). */
    @PostMapping("/email-challenges")
    ResponseEntity<EmailChallengeResponse> sendEmailChallenge(MemberPrincipal member) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(withdrawalChallengeService.send(member));
    }

    /**
     * 인자 순서대로 확인해 토큰 인증(401, 409)이 본문 형식(400)보다 먼저다. 현재 세션(401)은 세션 행을 잠근 트랜잭션에서 봐야 해서 본문 다음이다.
     * 성공하면 갱신 쿠키를 지운다. 실패는 예외로 끝나 Set-Cookie가 없으므로 쓰던 쿠키가 남는다.
     */
    @PostMapping
    ResponseEntity<WithdrawalStatusResponse> schedule(MemberPrincipal member, @Valid @RequestBody WithdrawalRequest request) {
        WithdrawalStatusResponse scheduled = withdrawalService.schedule(member, request);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .header(HttpHeaders.SET_COOKIE, MemberCookies.of(MemberCookies.REFRESH_NAME, "", Duration.ZERO).toString())
                .body(scheduled);
    }
}

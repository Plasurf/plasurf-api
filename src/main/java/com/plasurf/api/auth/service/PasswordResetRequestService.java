package com.plasurf.api.auth.service;

import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.SourceAddress;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 재설정 링크 요청 접수. 계정 조회, 한도 확인, 발송은 응답과 독립적으로 처리한다.
 * 근거: plasurf-docs design/authentication.md "비밀번호 설정과 재설정"
 */
@Service
@RequiredArgsConstructor
public class PasswordResetRequestService {

    private final PasswordResetLinkQueue queue;
    private final PasswordResetLinkIssuer issuer;

    public void accept(String rawEmail, SourceAddress source) {
        String email = EmailVerification.normalizeEmail(rawEmail);
        queue.submit(() -> issuer.issue(email, source));
    }
}

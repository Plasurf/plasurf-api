package com.plasurf.api.infra.mail;

/**
 * 이메일 인증 코드를 메일 발송 서비스에 넘긴다. 구현은 {@link ResendEmailCodeSender}(운영)와 {@link SmtpEmailCodeSender}(로컬)다.
 *
 * 구현은 발송 서비스가 접수했는지만 돌려준다. 제한 시간은 {@link EmailCodeDelivery}가 지킨다.
 * 근거: plasurf-docs design/authentication.md "이메일 확인과 발송" 3 (접수, 실패, 접수 미확인을 나눠 기록한다)
 * 주의: 이메일과 코드는 로그와 예외 메시지에 넣지 않는다 (docs/code-guide.md "9. 로그").
 */
public interface EmailCodeSender {

    /** 가입 코드를 보낸다. 접수를 확인하지 못했으면 예외를 던진다. 예외는 {@link EmailSendResult#FAILED}로 기록된다. */
    EmailSendResult send(String email, String code);

    /**
     * 용도에 맞는 문구로 보낸다. 용도를 나누지 않는 구현은 가입 코드만 보낼 수 있다.
     * 거절을 기본으로 둔 이유: 가입 문구로 대신 보내면 받는 사람이 삭제를 확인하는 코드인지 모른다.
     */
    default EmailSendResult send(EmailCodePurpose purpose, String email, String code) {
        if (purpose != EmailCodePurpose.SIGNUP) {
            throw new UnsupportedOperationException("이 발송기는 가입 코드만 보낼 수 있다: purpose=" + purpose);
        }
        return send(email, code);
    }
}

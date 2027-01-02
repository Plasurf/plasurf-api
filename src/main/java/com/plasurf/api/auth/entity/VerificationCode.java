package com.plasurf.api.auth.entity;

import java.security.SecureRandom;
import java.util.Locale;

/**
 * 메일로 보내는 6자리 숫자 코드. 원문은 메일로만 나가고 DB에는 HMAC만 남는다.
 *
 * 근거: plasurf-docs design/authentication.md "이메일 확인과 발송" 5 (숫자 코드는 6자리)
 * 직접 정함(2026-12-10, C3 작업 지시): SecureRandom으로 0~999999를 뽑아 앞을 0으로 채운다. 숫자로 바꾸면 앞자리 0이 사라진다.
 * 주의: 서식은 Locale.ROOT로 만든다. 기본 로캘이 ar-EG, fa-IR이면 String.format이 아랍 숫자를 쓴다(PR #20 리뷰).
 */
public record VerificationCode(String value) {

    private static final int BOUND = 1_000_000;
    private static final SecureRandom RANDOM = new SecureRandom();

    public static VerificationCode generate() {
        return of(RANDOM.nextInt(BOUND));
    }

    static VerificationCode of(int number) {
        return new VerificationCode(String.format(Locale.ROOT, "%06d", number));
    }

    /** 기본 toString은 원문을 찍는다. 예외나 로그로 새지 않게 가린다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "VerificationCode[<hidden>]";
    }
}

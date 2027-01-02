package com.plasurf.api.infra.mail;

import java.util.Map;

/**
 * 인증 메일의 제목과 본문. SMTP와 Resend 발송기가 함께 쓴다.
 *
 * 메일 문구는 문서에 값이 없어 정했다(가입 2026-12-11, 이슈 #46, 프로필 삭제 2026-12-13, 이슈 #80, 계정 탈퇴 2026-12-20, 이슈 #95).
 * 프로필 삭제와 계정 탈퇴는 잃는 것이 커서 제목과 본문에 동작을 적고, 요청하지 않은 사람이 코드를 알려 주지 않게 안내한다.
 * "10분"의 근거: plasurf-docs design/authentication.md "이메일 확인과 발송" 5
 *
 * @param body 코드나 링크가 들어갈 자리 %s 하나를 가진다
 */
record EmailCodeWording(String subject, String body) {

    private static final Map<EmailCodePurpose, EmailCodeWording> WORDINGS = Map.of(
            EmailCodePurpose.SIGNUP, new EmailCodeWording("[Plasurf] 이메일 인증 코드",
                    "Plasurf 인증 코드는 %s 입니다. 10분 동안 사용할 수 있어요. 요청하지 않았다면 이 메일을 무시해 주세요."),
            EmailCodePurpose.PROFILE_DELETE, new EmailCodeWording("[Plasurf] 프로필 삭제 인증 코드",
                    "Plasurf 프로필 삭제 인증 코드는 %s 입니다. 10분 동안 사용할 수 있어요. "
                            + "요청하지 않았다면 이 메일을 무시하고, 코드를 다른 사람에게 알려 주지 마세요."),
            EmailCodePurpose.WITHDRAWAL_REQUEST, new EmailCodeWording("[Plasurf] 계정 탈퇴 인증 코드",
                    "Plasurf 계정 탈퇴 인증 코드는 %s 입니다. 10분 동안 사용할 수 있어요. "
                            + "요청하지 않았다면 이 메일을 무시하고, 코드를 다른 사람에게 알려 주지 마세요."),
            // 소셜 계정의 첫 비밀번호도 같은 메일이라 "재설정"이라고만 쓰지 않는다. 탈퇴 예약 계정은 더 일찍 만료될 수 있어 "최대"다.
            EmailCodePurpose.PASSWORD_RESET, new EmailCodeWording("[Plasurf] 비밀번호 설정 링크",
                    "아래 링크에서 Plasurf 비밀번호를 설정해 주세요. 링크는 최대 30분 동안 사용할 수 있어요.\n\n%s\n\n"
                            + "요청하지 않았다면 이 메일을 무시해 주세요."));

    static EmailCodeWording of(EmailCodePurpose purpose) {
        return WORDINGS.get(purpose);
    }
}

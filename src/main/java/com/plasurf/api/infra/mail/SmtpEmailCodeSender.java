package com.plasurf.api.infra.mail;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * SMTP로 인증 코드 메일을 보낸다. 로컬은 Mailpit, 운영은 배포 때 설정만 바꿔 Resend의 SMTP를 쓴다(2026-12-12 결정).
 *
 * 접속 설정과 시간 제한은 application-api.yml의 spring.mail이다.
 * 주의: 본문에 코드가 있으므로 JavaMail 디버그 로그(mail.debug)를 켜지 않는다 (docs/code-guide.md "9. 로그").
 */
@Component
@ConditionalOnProperty(name = "plasurf.mail.sender", havingValue = "smtp")
public class SmtpEmailCodeSender implements EmailCodeSender {

    /** 메일 문구는 문서에 값이 없어 정했다(2026-12-12, 이슈 #46). 인터페이스가 용도를 몰라 문구는 하나다. */
    private static final String SUBJECT = "[Plasurf] 이메일 인증 코드";
    /** "10분"의 근거: plasurf-docs design/authentication.md "이메일 확인과 발송" 5 */
    private static final String BODY = "Plasurf 인증 코드는 %s 입니다. 10분 동안 사용할 수 있어요. 요청하지 않았다면 이 메일을 무시해 주세요.";

    private final JavaMailSender mailSender;
    private final String from;

    /** 발신 주소 근거: plasurf-docs infrastructure/deployment.md "이메일 발송 · Amazon SES" */
    public SmtpEmailCodeSender(JavaMailSender mailSender, @Value("${plasurf.mail.from:no-reply@plasurf.com}") String from) {
        // 사용자명이 없으면 인증하지 않는다. 비밀번호만 남아 있으면 Jakarta Mail이 OS 계정 이름으로 인증을 시도해서 지운다.
        if (mailSender instanceof JavaMailSenderImpl smtp && !StringUtils.hasText(smtp.getUsername())) {
            smtp.setPassword(null);
        }
        this.mailSender = mailSender;
        this.from = from;
    }

    /** 예외 없이 끝나면 SMTP 서버가 받은 것이다. 제목에는 코드를 넣지 않는다(알림 미리보기와 메일 목록에 드러난다). */
    @Override
    public EmailSendResult send(String email, String code) {
        SimpleMailMessage message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(email);
        message.setSubject(SUBJECT);
        message.setText(BODY.formatted(code));
        mailSender.send(message);
        return EmailSendResult.ACCEPTED;
    }
}

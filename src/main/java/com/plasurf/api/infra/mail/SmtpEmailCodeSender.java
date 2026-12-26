package com.plasurf.api.infra.mail;

import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.MimeMessage;
import java.io.IOException;
import java.io.OutputStream;
import java.time.Clock;
import java.util.Date;
import java.util.Map;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.eclipse.angus.mail.smtp.SMTPSendFailedException;
import org.eclipse.angus.mail.smtp.SMTPSenderFailedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * SMTP로 인증 코드 메일을 보낸다. 로컬은 Mailpit이고, 운영 발송 서비스는 배포 때 설정한다(2026-12-11 결정).
 *
 * 접속 설정과 시간 제한은 application-api.yml의 spring.mail이다.
 * {@link JavaMailSenderImpl#send}를 쓰지 않는다. 연결 실패와 전송 중 응답 유실을 같은 예외로 알려 접수 미확인을 가려낼 수 없다.
 * 주의: 본문에 코드가 있으므로 JavaMail 디버그 로그(mail.debug)를 켜지 않는다 (docs/code-guide.md "9. 로그").
 */
@Component
@ConditionalOnProperty(name = "plasurf.mail.sender", havingValue = "smtp")
public class SmtpEmailCodeSender implements EmailCodeSender {

    /**
     * 메일 문구는 문서에 값이 없어 정했다(가입 2026-12-11, 이슈 #46, 프로필 삭제 2026-12-13, 이슈 #80, 계정 탈퇴 2026-12-20, 이슈 #95).
     * 프로필 삭제와 계정 탈퇴는 잃는 것이 커서 제목과 본문에 동작을 적고, 요청하지 않은 사람이 코드를 알려 주지 않게 안내한다.
     * "10분"의 근거: plasurf-docs design/authentication.md "이메일 확인과 발송" 5
     */
    private static final Map<EmailCodePurpose, Wording> WORDINGS = Map.of(
            EmailCodePurpose.SIGNUP, new Wording("[Plasurf] 이메일 인증 코드",
                    "Plasurf 인증 코드는 %s 입니다. 10분 동안 사용할 수 있어요. 요청하지 않았다면 이 메일을 무시해 주세요."),
            EmailCodePurpose.PROFILE_DELETE, new Wording("[Plasurf] 프로필 삭제 인증 코드",
                    "Plasurf 프로필 삭제 인증 코드는 %s 입니다. 10분 동안 사용할 수 있어요. "
                            + "요청하지 않았다면 이 메일을 무시하고, 코드를 다른 사람에게 알려 주지 마세요."),
            EmailCodePurpose.WITHDRAWAL_REQUEST, new Wording("[Plasurf] 계정 탈퇴 인증 코드",
                    "Plasurf 계정 탈퇴 인증 코드는 %s 입니다. 10분 동안 사용할 수 있어요. "
                            + "요청하지 않았다면 이 메일을 무시하고, 코드를 다른 사람에게 알려 주지 마세요."),
            // 소셜 계정의 첫 비밀번호도 같은 메일이라 "재설정"이라고만 쓰지 않는다. 탈퇴 예약 계정은 더 일찍 만료될 수 있어 "최대"다.
            EmailCodePurpose.PASSWORD_RESET, new Wording("[Plasurf] 비밀번호 설정 링크",
                    "아래 링크에서 Plasurf 비밀번호를 설정해 주세요. 링크는 최대 30분 동안 사용할 수 있어요.\n\n%s\n\n"
                            + "요청하지 않았다면 이 메일을 무시해 주세요."));

    private final JavaMailSenderImpl smtp;
    private final String from;
    private final Clock clock;

    /** 발신 주소 근거: plasurf-docs infrastructure/deployment.md "이메일 발송 · Amazon SES" */
    public SmtpEmailCodeSender(
            JavaMailSenderImpl smtp, @Value("${plasurf.mail.from:no-reply@plasurf.com}") String from, Clock clock) {
        this.smtp = smtp;
        this.from = from;
        this.clock = clock;
    }

    @Override
    public EmailSendResult send(String email, String code) {
        return send(EmailCodePurpose.SIGNUP, email, code);
    }

    /**
     * 서버가 받았다고 답하면 접수, 오류 코드로 거절하거나 본문을 넘기기 전에 끊기면 실패, 본문을 넘기기 시작한 뒤 답을 받지 못하면
     * 접수 미확인이다.
     * PASSWORD_RESET은 code 자리에 링크 주소를 받는다.
     * 제목에는 코드를 넣지 않는다(알림 미리보기와 메일 목록에 드러난다).
     *
     * 근거: plasurf-docs design/authentication.md "이메일 확인과 발송" 3
     */
    @Override
    public EmailSendResult send(EmailCodePurpose purpose, String email, String code) {
        TrackedMessage message = compose(WORDINGS.get(purpose), email, code);
        Transport transport = connect();
        try {
            transport.sendMessage(message, message.getRecipients(Message.RecipientType.TO));
            return EmailSendResult.ACCEPTED;
        } catch (MessagingException e) {
            if (!message.bodyStarted || rejected(e)) {
                throw new MailSendException("SMTP 서버가 메일을 받지 않았다", e);
            }
            // 서버가 받았는데 답만 잃었을 수 있다. 애매하면 미확인으로 둬 기존 코드를 유지한다.
            return EmailSendResult.UNCONFIRMED;
        } finally {
            close(transport);
        }
    }

    private TrackedMessage compose(Wording wording, String email, String code) {
        try {
            TrackedMessage message = new TrackedMessage(smtp.getSession());
            MimeMessageHelper helper = new MimeMessageHelper(message, "UTF-8");
            helper.setFrom(from);
            helper.setTo(email);
            helper.setSubject(wording.subject());
            helper.setText(wording.body().formatted(code));
            helper.setSentDate(Date.from(clock.instant()));
            message.saveChanges();
            return message;
        } catch (MessagingException e) {
            throw new MailPreparationException(e);
        }
    }

    /** 여기서 실패하면 메일을 넘기기 전이라 실패다. */
    private Transport connect() {
        Session session = smtp.getSession();
        try {
            Transport transport = session.getTransport("smtp");
            // 사용자명이 없으면 인증하지 않는다. 비밀번호만 넘기면 Jakarta Mail이 OS 계정 이름으로 인증을 시도해서 같이 뺀다.
            boolean authenticate = StringUtils.hasText(smtp.getUsername());
            transport.connect(
                    smtp.getHost(),
                    smtp.getPort(),
                    authenticate ? smtp.getUsername() : null,
                    authenticate ? smtp.getPassword() : null);
            return transport;
        } catch (MessagingException e) {
            throw new MailSendException("SMTP 서버에 연결하지 못했다", e);
        }
    }

    /**
     * 서버가 오류 코드(400 이상)로 답했는지 본다.
     * 주의: 예외 종류만 보면 안 된다. Angus Mail은 답을 받기 전에 연결이 끊겨도 코드 -1의 SMTPSendFailedException을 던진다.
     */
    private static boolean rejected(MessagingException e) {
        for (Exception cause = e; cause instanceof MessagingException chained; cause = chained.getNextException()) {
            int returnCode = switch (cause) {
                case SMTPSendFailedException failed -> failed.getReturnCode();
                case SMTPAddressFailedException failed -> failed.getReturnCode();
                case SMTPSenderFailedException failed -> failed.getReturnCode();
                default -> -1;
            };
            if (returnCode >= 400) {
                return true;
            }
        }
        return false;
    }

    /**
     * 본문을 넘기기 시작했는지 기억하는 메일. Transport는 서버가 DATA를 354로 허락한 뒤에만 writeTo를 부른다.
     * 버린 방법: SMTPTransport.getLastReturnCode()가 354인지 보기. 답을 기다리다 끊기면 Angus Mail이 이 값을 -1로 덮어쓴다.
     */
    private static final class TrackedMessage extends MimeMessage {

        private boolean bodyStarted;

        TrackedMessage(Session session) {
            super(session);
        }

        @Override
        public void writeTo(OutputStream out, String[] ignoreList) throws IOException, MessagingException {
            bodyStarted = true;
            super.writeTo(out, ignoreList);
        }
    }

    /** @param body 코드나 링크가 들어갈 자리 %s 하나를 가진다 */
    private record Wording(String subject, String body) {
    }

    private static void close(Transport transport) {
        try {
            transport.close();
        } catch (MessagingException e) {
            // 접수 여부는 이미 정해졌다. 닫기 실패로 결과를 바꾸지 않는다.
        }
    }
}

package com.plasurf.api.infra.mail;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 메일을 보내지 않고 받은 코드를 메모리에만 두는 가짜 발송기. 테스트에서 쓴다.
 *
 * 로컬에서 코드를 화면으로 받아 보려면 {@link SmtpEmailCodeSender}와 Mailpit을 쓴다.
 * 주의: plasurf.mail.sender=fake일 때만 뜬다. 값이 없으면 발송기가 없어 발송이 늘 실패한다(EmailCodeDelivery).
 *       기본이 가짜면 운영에서 메일 없이 성공을 돌려준다(PR #20 리뷰).
 *       코드와 이메일을 로그에 쓰지 않는다. 보낸 코드는 {@link #sent()}로 본다.
 */
@Component
@ConditionalOnProperty(name = "plasurf.mail.sender", havingValue = "fake")
public class InMemoryEmailCodeSender implements EmailCodeSender {

    private static final Logger log = LoggerFactory.getLogger(InMemoryEmailCodeSender.class);
    /** 직접 정함: 오래 띄운 로컬 서버에서 끝없이 쌓이지 않게 최근 것만 둔다. */
    private static final int KEEP = 100;

    private final Deque<SentCode> sent = new ArrayDeque<>();

    public InMemoryEmailCodeSender() {
        log.warn("가짜 메일 발송기를 쓴다. 인증 코드 메일이 실제로 나가지 않는다.");
    }

    @Override
    public synchronized EmailSendResult send(String email, String code) {
        sent.addLast(new SentCode(email, code));
        if (sent.size() > KEEP) {
            sent.removeFirst();
        }
        return EmailSendResult.ACCEPTED;
    }

    /** 실제로 보내지 않아 용도마다 다른 문구가 없다. */
    @Override
    public EmailSendResult send(EmailCodePurpose purpose, String email, String code) {
        return send(email, code);
    }

    public synchronized List<SentCode> sent() {
        return List.copyOf(sent);
    }

    public synchronized void clear() {
        sent.clear();
    }

    public record SentCode(String email, String code) {

        @Override
        public String toString() {
            return "SentCode[<hidden>]";
        }
    }
}

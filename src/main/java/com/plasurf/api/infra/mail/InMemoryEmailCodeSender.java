package com.plasurf.api.infra.mail;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 메일을 보내지 않고 받은 코드를 메모리에만 두는 가짜 발송기. 로컬 실행과 테스트에서 쓴다.
 *
 * 직접 정함(2026-12-10, C3 작업 지시): SES 연동은 IAM 설정이 필요해 별도 이슈로 미룬다. 그때까지 늘 접수로 답한다.
 * 주의: 코드와 이메일을 로그에 쓰지 않는다. 로컬에서 코드가 필요하면 디버거나 테스트에서 {@link #sent()}로 본다.
 *       SES 구현이 생기면 이 빈은 로컬과 테스트에서만 뜨게 바꾼다.
 */
@Component
public class InMemoryEmailCodeSender implements EmailCodeSender {

    private static final Logger log = LoggerFactory.getLogger(InMemoryEmailCodeSender.class);

    private final List<SentCode> sent = new CopyOnWriteArrayList<>();

    public InMemoryEmailCodeSender() {
        log.warn("가짜 메일 발송기를 쓴다. 인증 코드 메일이 실제로 나가지 않는다.");
    }

    @Override
    public EmailSendResult send(String email, String code) {
        sent.add(new SentCode(email, code));
        return EmailSendResult.ACCEPTED;
    }

    public List<SentCode> sent() {
        return List.copyOf(sent);
    }

    public void clear() {
        sent.clear();
    }

    public record SentCode(String email, String code) {

        @Override
        public String toString() {
            return "SentCode[<hidden>]";
        }
    }
}

package com.plasurf.api.infra.mail;

import com.plasurf.api.infra.metrics.MemberMetrics;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 발송기를 제한 시간 안에서만 기다린다. 시간이 지나면 기다리기를 그만두고 접수 미확인으로 본다.
 *
 * 근거: plasurf-docs design/authentication.md "이메일 확인과 발송" 2 (발송 응답은 트랜잭션 밖에서 제한 시간을 두고 기다린다)
 * 이유: 발송기 구현마다 시간 제한을 맡기면 구현 하나가 빠뜨렸을 때 요청이 끝없이 걸린다. 여기 한 곳에서 지킨다.
 */
@Component
public class EmailCodeDelivery {

    private static final Logger log = LoggerFactory.getLogger(EmailCodeDelivery.class);

    /** 비어 있으면 발송기를 고르지 않은 설정이다. 그때는 늘 실패로 답한다(메일 없이 성공하지 않게, PR #20 리뷰). */
    private final Optional<EmailCodeSender> sender;
    private final Duration timeout;
    private final MemberMetrics metrics;

    /** 제한 시간은 문서에 값이 없어 직접 정했다(기본 5초, 2026-12-10 C3 작업 지시). */
    public EmailCodeDelivery(Optional<EmailCodeSender> sender, @Value("${plasurf.mail.send-timeout:5s}") Duration timeout,
            MemberMetrics metrics) {
        this.sender = sender;
        this.timeout = timeout;
        this.metrics = metrics;
    }

    public Duration timeout() {
        return timeout;
    }

    /** 가입 코드를 보낸다. */
    public EmailSendResult deliver(String email, String code) {
        return deliver(EmailCodePurpose.SIGNUP, email, code);
    }

    public EmailSendResult deliver(EmailCodePurpose purpose, String email, String code) {
        EmailSendResult result = attempt(purpose, email, code);
        metrics.mailSent(purpose, result);
        return result;
    }

    private EmailSendResult attempt(EmailCodePurpose purpose, String email, String code) {
        if (sender.isEmpty()) {
            log.error("메일 발송기가 없어 보내지 못했다. plasurf.mail.sender를 확인한다.");
            return EmailSendResult.FAILED;
        }
        FutureTask<EmailSendResult> task = new FutureTask<>(() -> sender.get().send(purpose, email, code));
        Thread.ofVirtual().name("email-code-send").start(task);
        try {
            return task.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            log.warn("메일 발송 접수를 제한 시간 안에 확인하지 못했다: timeout={}", timeout);
            return EmailSendResult.UNCONFIRMED;
        } catch (ExecutionException e) {
            // 예외 메시지에 주소가 들어 있을 수 있어 종류만 남긴다.
            log.warn("메일 발송이 실패했다: cause={}", e.getCause().getClass().getName());
            return EmailSendResult.FAILED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            task.cancel(true);
            return EmailSendResult.UNCONFIRMED;
        }
    }
}

package com.plasurf.api.infra.mail;

import com.plasurf.api.infra.metrics.MemberMetrics;
import com.plasurf.api.infra.metrics.MemberMetrics.ProviderLimit;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.net.ssl.SSLHandshakeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Resend HTTPS API로 인증 코드 메일을 보낸다. 운영 발송기다.
 *
 * 자동으로 다시 보내지 않는다. 접수 미확인인 메일을 다시 보내면 코드나 링크가 두 번 나갈 수 있다. 그래서 Idempotency-Key도 없다.
 * 리다이렉트를 따라가지 않는다. API 키와 코드가 다른 주소로 나가지 않게 한다.
 * 주의: 오류 응답의 본문에는 이메일 주소가 들어 있을 수 있어 로그에는 결과, 상태 코드, 예외 종류만 남긴다(docs/code-guide.md "9. 로그").
 *
 * 근거: plasurf-docs design/authentication.md "이메일 확인과 발송", https://resend.com/docs/api-reference/emails/send-email
 */
@Component
@ConditionalOnProperty(name = "plasurf.mail.sender", havingValue = "resend")
public class ResendEmailCodeSender implements EmailCodeSender {

    static final URI ENDPOINT = URI.create("https://api.resend.com/emails");

    private static final Logger log = LoggerFactory.getLogger(ResendEmailCodeSender.class);

    /** 헤더에 넣을 수 있는 공백 아닌 ASCII. */
    private static final Pattern API_KEY = Pattern.compile("[\\x21-\\x7e]+");

    private static final int TOO_MANY_REQUESTS = 429;

    // 한도 초과 본문을 읽는 범위. 직접 정함: 관리자 백엔드와 같다.
    private static final int LIMIT_BODY_BYTES = 16 * 1024;
    private static final Duration LIMIT_BODY_TIMEOUT = Duration.ofSeconds(2);

    /** 근거: plasurf-docs infrastructure/operations.md "앱에서 보내는 지표", https://resend.com/docs/api-reference/errors */
    private static final Map<String, ProviderLimit> PROVIDER_LIMITS = Map.of(
            "rate_limit_exceeded", ProviderLimit.REQUEST_RATE,
            "daily_quota_exceeded", ProviderLimit.DAILY_QUOTA,
            "monthly_quota_exceeded", ProviderLimit.MONTHLY_QUOTA);

    private final String apiKey;
    private final String from;
    private final Duration timeout;
    private final MemberMetrics metrics;
    private final JsonMapper json;
    private final URI endpoint;
    private final HttpClient http;

    /** 발신 주소 근거: plasurf-docs infrastructure/deployment.md "이메일 발송 · Resend" */
    @Autowired
    public ResendEmailCodeSender(
            @Value("${plasurf.mail.resend.api-key:}") String apiKey,
            @Value("${plasurf.mail.from:no-reply@plasurf.com}") String from,
            @Value("${plasurf.mail.send-timeout:5s}") Duration timeout,
            MemberMetrics metrics,
            JsonMapper json) {
        this(apiKey, from, timeout, metrics, json, ENDPOINT);
    }

    ResendEmailCodeSender(String apiKey, String from, Duration timeout, MemberMetrics metrics, JsonMapper json, URI endpoint) {
        // 줄바꿈이 섞인 키를 JDK에 넘기면 예외 메시지에 키 값이 담긴다. 시작할 때 먼저 막고 메시지에 값을 넣지 않는다.
        if (!API_KEY.matcher(apiKey).matches()) {
            throw new IllegalStateException(
                    "plasurf.mail.sender=resend이면 공백이나 줄바꿈이 없는 ASCII API 키(PLASURF_RESEND_API_KEY)가 필요하다");
        }
        this.apiKey = apiKey;
        this.from = from;
        this.timeout = timeout;
        this.metrics = metrics;
        this.json = json;
        this.endpoint = endpoint;
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(timeout)
                .build();
    }

    @Override
    public EmailSendResult send(String email, String code) {
        return send(EmailCodePurpose.SIGNUP, email, code);
    }

    /**
     * 성공 응답에 이메일 id가 있으면 접수, 요청을 넘기지 못했거나 4xx(한도 초과 429 포함)면 실패다.
     * 나머지(3xx, 5xx, 응답 유실, id 없는 성공 응답)는 받았는지 알 수 없어 접수 미확인이다.
     * PASSWORD_RESET은 code 자리에 링크 주소를 받는다.
     *
     * 근거: plasurf-docs design/authentication.md "이메일 확인과 발송" 3
     */
    @Override
    public EmailSendResult send(EmailCodePurpose purpose, String email, String code) {
        HttpResponse<InputStream> response;
        try {
            // 헤더만 받으면 돌아온다. 본문까지 기다리면 거절을 확인하고도 본문이 끊겨 접수 미확인이 된다.
            response = http.send(request(EmailCodeWording.of(purpose), email, code), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            EmailSendResult result = neverSent(e) ? EmailSendResult.FAILED : EmailSendResult.UNCONFIRMED;
            log.warn("Resend 응답을 받지 못했다: result={}, cause={}", result, e.getClass().getName());
            return result;
        } catch (InterruptedException e) {
            // EmailCodeDelivery가 기다리기를 그만뒀다. 요청이 이미 나갔을 수 있다.
            Thread.currentThread().interrupt();
            return EmailSendResult.UNCONFIRMED;
        }
        int status = response.statusCode();
        if (status == TOO_MANY_REQUESTS) {
            countProviderLimit(purpose, response.body());
            return notAccepted(EmailSendResult.FAILED, status);
        }
        try (InputStream body = response.body()) {
            if (status >= 200 && status < 300) {
                return hasEmailId(body) ? EmailSendResult.ACCEPTED : notAccepted(EmailSendResult.UNCONFIRMED, status);
            }
        } catch (IOException e) {
            // 읽기 실패는 hasEmailId가 처리한다. 여기는 닫기 실패라 상태 코드로 정한다.
        }
        return notAccepted(status >= 400 && status < 500 ? EmailSendResult.FAILED : EmailSendResult.UNCONFIRMED, status);
    }

    private HttpRequest request(EmailCodeWording wording, String email, String code) {
        byte[] body = json.writeValueAsBytes(Map.of(
                "from", from,
                "to", List.of(email),
                "subject", wording.subject(),
                "text", wording.body().formatted(code)));
        return HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build();
    }

    private static EmailSendResult notAccepted(EmailSendResult result, int status) {
        log.warn("Resend가 접수를 확인해 주지 않았다: result={}, http={}", result, status);
        return result;
    }

    /** 연결이나 TLS 협상에서 끝나 요청을 넘기지 않은 것이 확실한 경우. */
    static boolean neverSent(IOException e) {
        return e instanceof ConnectException || e instanceof HttpConnectTimeoutException || e instanceof SSLHandshakeException;
    }

    private boolean hasEmailId(InputStream body) {
        try {
            JsonNode id = json.readTree(body.readAllBytes()).get("id");
            return id != null && id.isString() && !id.stringValue().isBlank();
        } catch (IOException | JacksonException e) {
            return false;
        }
    }

    /**
     * 본문의 오류 코드로 한도 종류를 세고 본문을 닫는다.
     *
     * 실패는 이미 확정됐으므로 기다리지 않는다. 여기서 기다리면 본문이 늦을 때 발송 제한 시간을 넘겨 접수 미확인으로 바뀐다.
     * 본문이 멈추면 {@link #LIMIT_BODY_TIMEOUT} 뒤에 읽기를 끊고 세지 않는다.
     */
    private void countProviderLimit(EmailCodePurpose purpose, InputStream body) {
        Thread reader = Thread.ofVirtual().name("mail-limit").start(() -> {
            try (body) {
                JsonNode name = json.readTree(body.readNBytes(LIMIT_BODY_BYTES)).get("name");
                if (name != null && name.isString() && PROVIDER_LIMITS.containsKey(name.stringValue())) {
                    metrics.mailProviderLimitExceeded(purpose, PROVIDER_LIMITS.get(name.stringValue()));
                }
            } catch (IOException | JacksonException e) {
                // 읽지 못한 본문은 세지 않는다. 본문은 로그에 남기지 않는다.
            }
        });
        Thread.ofVirtual().name("mail-limit-timeout").start(() -> {
            try {
                if (!reader.join(LIMIT_BODY_TIMEOUT)) {
                    reader.interrupt();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }
}

package com.plasurf.api.infra.metrics;

import com.plasurf.api.infra.mail.EmailCodePurpose;
import com.plasurf.api.infra.mail.EmailSendResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 회원 API의 업무 지표. 라벨 값을 enum으로만 받아 이메일, IP, ID가 라벨에 들어갈 길이 없게 한다.
 * 근거: plasurf-docs infrastructure/operations.md "앱에서 보내는 지표"
 *
 * 모든 라벨 조합을 시작할 때 0으로 등록한다. 누적값이라 그래야 첫 발생도 증가로 보인다.
 * 이미지 처리기에는 싣지 않는다(MediaProcessorBeans).
 */
@Component
public class MemberMetrics {

    private static final String MEMBER = "MEMBER";

    /** 로그인 차단 대상. 지표의 scope 라벨 값이다. */
    public enum BlockScope {
        ACCOUNT,
        SOURCE
    }

    /** 메일 공급자의 발송 한도 종류. 지표의 limit_type 라벨 값이다. */
    public enum ProviderLimit {
        REQUEST_RATE,
        DAILY_QUOTA,
        MONTHLY_QUOTA
    }

    /** DB 오류로 중단된 소셜 로그인의 단계. 지표의 stage 라벨 값이다. */
    public enum OAuthStage {
        START,
        CALLBACK
    }

    private final Map<EmailCodePurpose, Map<EmailSendResult, Counter>> mailSends = new EnumMap<>(EmailCodePurpose.class);
    private final Map<EmailCodePurpose, Counter> mailRateLimited = new EnumMap<>(EmailCodePurpose.class);
    private final Map<EmailCodePurpose, Map<ProviderLimit, Counter>> mailProviderLimits = new EnumMap<>(EmailCodePurpose.class);
    private final Map<BlockScope, Counter> loginBlocks = new EnumMap<>(BlockScope.class);
    private final Map<OAuthStage, Counter> oauthInterruptions = new EnumMap<>(OAuthStage.class);

    public MemberMetrics(MeterRegistry registry) {
        for (EmailCodePurpose purpose : EmailCodePurpose.values()) {
            Map<EmailSendResult, Counter> results = new EnumMap<>(EmailSendResult.class);
            for (EmailSendResult result : EmailSendResult.values()) {
                results.put(result, Counter.builder(MetricNames.MAIL_SENDS)
                        .tags(MetricNames.REALM, MEMBER, MetricNames.PURPOSE, purpose.name(), MetricNames.RESULT, result.name())
                        .register(registry));
            }
            mailSends.put(purpose, results);
            mailRateLimited.put(purpose, Counter.builder(MetricNames.MAIL_RATE_LIMITED)
                    .tags(MetricNames.REALM, MEMBER, MetricNames.PURPOSE, purpose.name())
                    .register(registry));
            Map<ProviderLimit, Counter> limits = new EnumMap<>(ProviderLimit.class);
            for (ProviderLimit limit : ProviderLimit.values()) {
                limits.put(limit, Counter.builder(MetricNames.MAIL_PROVIDER_LIMIT_EXCEEDED)
                        .tags(MetricNames.REALM, MEMBER, MetricNames.PURPOSE, purpose.name(), MetricNames.LIMIT_TYPE, limit.name())
                        .register(registry));
            }
            mailProviderLimits.put(purpose, limits);
        }
        for (BlockScope scope : BlockScope.values()) {
            loginBlocks.put(scope, Counter.builder(MetricNames.LOGIN_BLOCKS)
                    .tags(MetricNames.REALM, MEMBER, MetricNames.SCOPE, scope.name())
                    .register(registry));
        }
        for (OAuthStage stage : OAuthStage.values()) {
            oauthInterruptions.put(stage, Counter.builder(MetricNames.OAUTH_INTERRUPTIONS)
                    .tags(MetricNames.STAGE, stage.name())
                    .register(registry));
        }
    }

    /** 발송 접수 결과가 정해진 때 */
    public void mailSent(EmailCodePurpose purpose, EmailSendResult result) {
        mailSends.get(purpose).get(result).increment();
    }

    /** 서비스 요청 한도로 발송하지 않은 때 */
    public void mailRateLimited(EmailCodePurpose purpose) {
        mailRateLimited.get(purpose).increment();
    }

    /** 메일 공급자가 발송 한도 초과로 거절한 때. 응답 하나에 한 번 */
    public void mailProviderLimitExceeded(EmailCodePurpose purpose, ProviderLimit limit) {
        mailProviderLimits.get(purpose).get(limit).increment();
    }

    /** 실패가 쌓여 새 차단이 시작된 때 */
    public void loginBlocked(BlockScope scope) {
        loginBlocks.get(scope).increment();
    }

    /** DB 오류로 중단된 때 */
    public void oauthInterrupted(OAuthStage stage) {
        oauthInterruptions.get(stage).increment();
    }
}

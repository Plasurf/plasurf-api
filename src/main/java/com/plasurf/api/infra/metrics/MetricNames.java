package com.plasurf.api.infra.metrics;

/**
 * 업무 지표의 이름과 라벨 이름. 더하면 application.yml의 management.metrics.enable에도 이름을 적는다.
 * 근거: plasurf-docs infrastructure/operations.md "앱에서 보내는 지표"
 */
public final class MetricNames {

    public static final String MAIL_SENDS = "plasurf.mail.sends";
    public static final String MAIL_RATE_LIMITED = "plasurf.mail.rate_limited";
    public static final String MAIL_PROVIDER_LIMIT_EXCEEDED = "plasurf.mail.provider_limit_exceeded";
    public static final String LOGIN_BLOCKS = "plasurf.login.blocks";
    public static final String OAUTH_INTERRUPTIONS = "plasurf.oauth.interruptions";
    public static final String MEDIA_CONVERSION_FAILURES = "plasurf.media.conversion_failures";

    public static final String REALM = "realm";
    public static final String PURPOSE = "purpose";
    public static final String RESULT = "result";
    public static final String LIMIT_TYPE = "limit_type";
    public static final String SCOPE = "scope";
    public static final String STAGE = "stage";
    public static final String CODE = "code";

    private MetricNames() {
    }
}

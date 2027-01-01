package com.plasurf.api.support;

import com.plasurf.api.infra.oauth.OAuthClient;
import com.plasurf.api.infra.oauth.OAuthIdentification;
import com.plasurf.api.infra.oauth.OAuthProvider;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/** 소셜 로그인 테스트의 가짜 공급자. kakao는 PKCE와 nonce를 쓰고 google은 쓰지 않는다. naver는 일부러 넣지 않았다. */
@TestConfiguration(proxyBeanMethods = false)
public class FakeOAuthProviders {

    /** 가짜가 기본으로 돌려주는 외부 식별자 */
    public static final String SUBJECT = "kakao-subject-9d41c7";

        @Bean
        FakeClient kakaoClient() {
            return new FakeClient(OAuthProvider.KAKAO, true);
        }

        @Bean
        FakeClient googleClient() {
            return new FakeClient(OAuthProvider.GOOGLE, false);
        }

    public static final class FakeClient implements OAuthClient {
        private final OAuthProvider provider;
        private final boolean secured;
        public final List<CodeExchange> exchanges = new CopyOnWriteArrayList<>();
        public volatile AuthorizationParameters started;
        public volatile Function<CodeExchange, OAuthIdentification> behavior;

        FakeClient(OAuthProvider provider, boolean secured) {
            this.provider = provider;
            this.secured = secured;
            reset();
        }

        public void reset() {
            exchanges.clear();
            started = null;
            behavior = exchange -> new OAuthIdentification.Identified(SUBJECT);
        }

        @Override
        public OAuthProvider provider() {
            return provider;
        }

        @Override
        public boolean usesPkce() {
            return secured;
        }

        @Override
        public boolean usesNonce() {
            return secured;
        }

        @Override
        public String authorizationUrl(AuthorizationParameters parameters) {
            started = parameters;
            return "https://provider.test/authorize?state=" + parameters.state();
        }

        @Override
        public OAuthIdentification identify(CodeExchange exchange) {
            exchanges.add(exchange);
            return behavior.apply(exchange);
        }
    }
}

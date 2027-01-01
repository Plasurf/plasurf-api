package com.plasurf.api.infra.oauth;

import com.plasurf.api.infra.oauth.OidcOAuthClient.Credentials;
import com.plasurf.api.infra.oauth.OidcOAuthClient.Issuer;
import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.BeanRegistrar;
import org.springframework.beans.factory.BeanRegistry;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;

/**
 * 앱 키가 있는 공급자만 빈으로 만든다. 없으면 그 공급자만 시작이 503이고 앱은 뜬다.
 * 설정: plasurf.oauth.{google|kakao|naver}.client-id, client-secret. 빈 문자열은 없는 것이다.
 * 근거: plasurf-docs design/api/authentication.md "소셜 로그인 시작"
 */
@Configuration(proxyBeanMethods = false)
@Import(OidcOAuthClientsConfig.Registrar.class)
class OidcOAuthClientsConfig {

    static class Registrar implements BeanRegistrar {

        private static final Logger log = LoggerFactory.getLogger(OidcOAuthClientsConfig.class);

        @Override
        public void register(BeanRegistry registry, Environment env) {
            // 동시 호출 상한은 공급자를 합친 수라 하나를 같이 쓴다.
            Semaphore permits = new Semaphore(OidcOAuthClient.MAX_CONCURRENT);
            HttpClient http = OidcOAuthClient.newHttpClient();
            for (Issuer issuer : List.of(Issuer.GOOGLE, Issuer.KAKAO, Issuer.NAVER)) {
                String prefix = "plasurf.oauth." + issuer.provider().code() + ".";
                String clientId = env.getProperty(prefix + "client-id", "").strip();
                String clientSecret = env.getProperty(prefix + "client-secret", "").strip();
                if (clientId.isEmpty() != clientSecret.isEmpty()) {
                    log.warn("OAuth 앱 키가 하나만 있어 공급자를 만들지 않는다. 빠진 설정: {}",
                            prefix + (clientId.isEmpty() ? "client-id" : "client-secret"));
                }
                if (clientId.isEmpty() || clientSecret.isEmpty()) {
                    continue;
                }
                Credentials credentials = new Credentials(clientId, clientSecret);
                registry.registerBean(issuer.provider().code() + "OAuthClient", OidcOAuthClient.class,
                        spec -> spec.supplier(context -> new OidcOAuthClient(issuer, credentials, permits, http,
                                context.bean(Clock.class), OidcOAuthClient.TIMEOUT)));
            }
        }
    }
}

package com.plasurf.api.auth.service;

import com.plasurf.api.infra.oauth.OAuthClient;
import com.plasurf.api.infra.oauth.OAuthProvider;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 설정된 공급자 구현. 구현이 하나도 없어도 앱은 시작한다.
 * 근거: plasurf-docs design/api/authentication.md "소셜 로그인 시작"(앱 키가 설정되지 않았으면 503)
 */
@Slf4j
@Component
public class OAuthClients {

    private final Map<OAuthProvider, OAuthClient> clients = new EnumMap<>(OAuthProvider.class);

    public OAuthClients(List<OAuthClient> implementations) {
        for (OAuthClient client : implementations) {
            if (clients.put(client.provider(), client) != null) {
                throw new IllegalStateException("같은 공급자의 구현이 둘 이상이다: " + client.provider().code());
            }
        }
        for (OAuthProvider provider : OAuthProvider.values()) {
            if (!clients.containsKey(provider)) {
                log.warn("소셜 로그인 공급자가 설정되지 않았다. 시작 요청은 503이다: provider={}", provider.code());
            }
        }
    }

    public Optional<OAuthClient> find(OAuthProvider provider) {
        return Optional.ofNullable(clients.get(provider));
    }
}

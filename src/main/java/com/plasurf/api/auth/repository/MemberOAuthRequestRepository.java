package com.plasurf.api.auth.repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 일회용 소셜 인증 시도. 근거: plasurf-docs design/data-model.md member_oauth_requests
 * JPA 엔티티를 두지 않는 이유: 고쳐 쓰지 않는 일회용 행이라 SQL 문장으로 충분하다.
 */
@Repository
@RequiredArgsConstructor
public class MemberOAuthRequestRepository {

    private final JdbcClient jdbc;

    /** 로그인용 시도를 넣는다. 세션 ID는 비운다(스키마 CHECK). */
    public void insertSignIn(byte[] stateHash, String provider, byte[] browserBindingHash, String returnPath, String pkceVerifier,
            byte[] nonceHash, Instant now, Instant expiresAt) {
        jdbc.sql("""
                        INSERT INTO member_oauth_requests (id, state_hash, provider, purpose, browser_binding_hash, return_path,
                            pkce_verifier, oidc_nonce_hash, created_at, expires_at)
                        VALUES (uuidv7(), :stateHash, :provider, 'SIGN_IN', :binding, :returnPath, :verifier, :nonceHash, :now, :expiresAt)
                        """)
                .param("stateHash", stateHash)
                .param("provider", provider)
                .param("binding", browserBindingHash)
                .param("returnPath", returnPath)
                .param("verifier", pkceVerifier)
                .param("nonceHash", nonceHash)
                .param("now", utc(now))
                .param("expiresAt", utc(expiresAt))
                .update();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}

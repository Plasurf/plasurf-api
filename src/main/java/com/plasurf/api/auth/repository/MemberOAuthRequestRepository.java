package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.OAuthPurpose;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * 일회용 소셜 인증 시도. 근거: plasurf-docs design/data-model.md member_oauth_requests
 * JPA 엔티티를 두지 않는 이유: 넣고 한 번 지우면서 읽는 것이 전부라 DELETE ... RETURNING을 그대로 쓴다.
 */
@Repository
@RequiredArgsConstructor
public class MemberOAuthRequestRepository {

    private final JdbcClient jdbc;

    /**
     * 콜백이 소비한 인증 시도.
     *
     * @param memberSessionId 연결을 시작한 회원 세션. 로그인용이면 null
     * @param pkceVerifier 쓰지 않는 공급자면 null
     * @param nonceHash 쓰지 않는 공급자면 null
     */
    public record Consumed(OAuthPurpose purpose, UUID memberSessionId, String returnPath, String pkceVerifier, byte[] nonceHash) {

        @Override
        public String toString() {
            return "Consumed[purpose=" + purpose + "]";
        }
    }

    /** 시도를 넣는다. 세션 ID는 연결용에만 있고 로그인용은 null이다(스키마 CHECK). */
    public void insert(byte[] stateHash, String provider, OAuthPurpose purpose, UUID memberSessionId, byte[] browserBindingHash,
            String returnPath, String pkceVerifier, byte[] nonceHash, Instant now, Instant expiresAt) {
        jdbc.sql("""
                        INSERT INTO member_oauth_requests (id, state_hash, provider, purpose, member_session_id, browser_binding_hash,
                            return_path, pkce_verifier, oidc_nonce_hash, created_at, expires_at)
                        VALUES (uuidv7(), :stateHash, :provider, :purpose, :sessionId, :binding, :returnPath, :verifier, :nonceHash,
                            :now, :expiresAt)
                        """)
                .param("stateHash", stateHash)
                .param("provider", provider)
                .param("purpose", purpose.name())
                .param("sessionId", memberSessionId)
                .param("binding", browserBindingHash)
                .param("returnPath", returnPath)
                .param("verifier", pkceVerifier)
                .param("nonceHash", nonceHash)
                .param("now", utc(now))
                .param("expiresAt", utc(expiresAt))
                .update();
    }

    /**
     * state, 공급자, 시작 브라우저가 모두 맞고 만료 전인 행을 지우면서 가져온다. 만료 시각과 같으면 이미 만료다.
     * 한 문장인 이유: 같은 콜백이 동시에 와도 한 요청만 행을 받는다. 근거: design/authentication.md "소셜 로그인과 연동" 2
     * 만료를 DB의 now()가 아니라 넘겨받은 시각으로 보는 이유: 저장할 때와 같은 시계(Clock)를 써야 한다.
     */
    public Optional<Consumed> consume(byte[] stateHash, String provider, byte[] browserBindingHash, Instant now) {
        return jdbc.sql("""
                        DELETE FROM member_oauth_requests
                        WHERE state_hash = :stateHash AND provider = :provider AND browser_binding_hash = :binding AND expires_at > :now
                        RETURNING purpose, member_session_id, return_path, pkce_verifier, oidc_nonce_hash
                        """)
                .param("stateHash", stateHash)
                .param("provider", provider)
                .param("binding", browserBindingHash)
                .param("now", utc(now))
                .query((rs, row) -> new Consumed(OAuthPurpose.valueOf(rs.getString("purpose")),
                        rs.getObject("member_session_id", UUID.class), rs.getString("return_path"),
                        rs.getString("pkce_verifier"), rs.getBytes("oidc_nonce_hash")))
                .optional();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}

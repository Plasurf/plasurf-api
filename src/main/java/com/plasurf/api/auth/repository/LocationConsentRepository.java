package com.plasurf.api.auth.repository;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * account_location_consents. 종료되지 않은 행은 계정당 하나다.
 * 엔티티를 두지 않는 이유: 회원 계정은 ended_at, end_reason만 고칠 수 있어 모든 컬럼을 쓰는 JPA 갱신은 권한 오류가 난다.
 * 근거: plasurf-infra migrations V24, afterMigrate__zz_service_role_grants.sql
 */
@Repository
@RequiredArgsConstructor
public class LocationConsentRepository {

    private final JdbcTemplate jdbc;

    public Optional<String> findActiveVersion(UUID accountId) {
        return jdbc.queryForList("SELECT version FROM account_location_consents WHERE account_id = ? AND ended_at IS NULL",
                        String.class, accountId)
                .stream()
                .findFirst();
    }

    /**
     * 종료되지 않은 행을 끝내고 저장한 종료 시각을 돌려준다. 그런 행이 없으면 비어 있다.
     * 서버마다 시계가 조금 달라 now가 동의 시각보다 앞설 수 있고 DB 제약이 이를 막으므로 둘 중 늦은 값을 쓴다.
     */
    public Optional<Instant> end(UUID accountId, String reason, Instant now) {
        return jdbc.query("UPDATE account_location_consents SET ended_at = GREATEST(accepted_at, ?), end_reason = ? "
                                + "WHERE account_id = ? AND ended_at IS NULL RETURNING ended_at",
                        (rs, row) -> rs.getTimestamp(1).toInstant(), Timestamp.from(now), reason, accountId)
                .stream()
                .findFirst();
    }

    public void insert(UUID accountId, String code, String version, Instant acceptedAt) {
        jdbc.update("INSERT INTO account_location_consents (id, account_id, consent_code, version, accepted_at) "
                + "VALUES (uuidv7(), ?, ?, ?, ?)", accountId, code, version, Timestamp.from(acceptedAt));
    }
}

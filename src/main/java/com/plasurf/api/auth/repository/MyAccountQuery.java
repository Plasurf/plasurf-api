package com.plasurf.api.auth.repository;

import java.sql.Array;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 내 계정 조회에 필요한 값을 한 번에 읽는다. 근거: plasurf-docs design/api/authentication.md "내 계정 조회"
 * JPA 대신 SQL로 읽는 이유: oauth_identities는 아직 엔티티가 없고, 값 네 개를 위해 엔티티 넷을 따로 불러올 필요가 없다.
 */
@Repository
@RequiredArgsConstructor
public class MyAccountQuery {

    /** 기본 프로필은 활성 프로필 중 is_default다(고유 인덱스 uq_profiles_active_default). 공급자는 응답 순서를 고정하려고 이름순으로 둔다. */
    private static final String SQL = "SELECT a.email, "
            + "(SELECT p.id FROM profiles p WHERE p.account_id = a.id AND p.status = 'ACTIVE' AND p.is_default) AS default_profile_id, "
            + "EXISTS (SELECT 1 FROM password_credentials c WHERE c.account_id = a.id) AS has_password, "
            + "ARRAY(SELECT o.provider FROM oauth_identities o WHERE o.account_id = a.id ORDER BY o.provider) AS providers "
            + "FROM accounts a WHERE a.id = ?";

    private final JdbcTemplate jdbc;

    public Optional<AccountSummary> find(UUID accountId) {
        return jdbc.query(SQL, (rs, row) -> new AccountSummary(rs.getString("email"), rs.getObject("default_profile_id", UUID.class),
                        rs.getBoolean("has_password"), providers(rs.getArray("providers"))), accountId)
                .stream()
                .findFirst();
    }

    private static List<String> providers(Array array) throws SQLException {
        return List.of((String[]) array.getArray());
    }

    /** 기본 프로필이 없으면 defaultProfileId는 null이다. */
    public record AccountSummary(String email, UUID defaultProfileId, boolean hasPassword, List<String> linkedProviders) {

        /** 기본 toString은 이메일을 찍는다 (docs/code-guide.md "9. 로그"). */
        @Override
        public String toString() {
            return "AccountSummary[email=<hidden>, defaultProfileId=" + defaultProfileId + "]";
        }
    }
}

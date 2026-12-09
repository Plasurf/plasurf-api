package com.plasurf.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.support.PostgresTestDatabase;
import java.sql.SQLException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 앱이 회원 백엔드 계정으로 DB에 붙고, plasurf-infra 마이그레이션이 적용됐는지 확인한다.
 * 기준: plasurf-docs infrastructure/postgresql.md "접근과 권한", plasurf-infra migrations/README.md
 */
@SpringBootTest
@Import(PostgresTestDatabase.class)
@DisplayName("DB 연결")
class DatabaseConnectionTest {

    /** PostgreSQL 권한 부족 오류 코드 insufficient_privilege */
    private static final String INSUFFICIENT_PRIVILEGE = "42501";

    @Autowired
    JdbcTemplate jdbc;

    @Test
    @DisplayName("회원 백엔드 계정으로 접속해 마이그레이션이 만든 signup_sessions를 조회할 수 있다")
    void connectsAsMemberToMigratedSchema() {
        String user = jdbc.queryForObject("SELECT current_user", String.class);
        Long rows = jdbc.queryForObject("SELECT count(*) FROM signup_sessions", Long.class);

        assertThat(user).isEqualTo(PostgresTestDatabase.MEMBER_USER);
        assertThat(rows).isZero();
    }

    @Test
    @DisplayName("회원 백엔드 계정은 관리자 백엔드가 쓰는 테이블에 쓸 수 없다")
    void memberCannotWriteAdminOwnedTable() {
        assertThatThrownBy(() -> jdbc.update("DELETE FROM places"))
                .rootCause()
                .isInstanceOfSatisfying(SQLException.class, e ->
                        assertThat(e.getSQLState()).isEqualTo(INSUFFICIENT_PRIVILEGE));
    }
}

package com.plasurf.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.support.PostgresTestDatabase;
import java.sql.SQLException;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 앱이 회원 백엔드 계정으로 DB에 붙고, plasurf-infra 마이그레이션이 적용됐는지 확인한다.
 * 권한 기대값은 회원 백엔드의 쓰기 범위를 흉내 낸 docker/postgres/flyway-callbacks/afterMigrate__member_grants.sql을 따른다.
 * 기준: plasurf-docs infrastructure/postgresql.md "접근과 권한", plasurf-infra migrations/README.md
 */
@SpringBootTest
@Import(PostgresTestDatabase.class)
@DisplayName("DB 연결")
class DatabaseConnectionTest {

    /** PostgreSQL 권한 부족 오류 코드 insufficient_privilege */
    private static final String INSUFFICIENT_PRIVILEGE = "42501";

    private final JdbcTemplate jdbc;

    @Autowired
    DatabaseConnectionTest(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Test
    @DisplayName("회원 백엔드 계정으로 접속해 마이그레이션이 만든 signup_sessions를 조회할 수 있다")
    void connectsAsMemberToMigratedSchema() {
        String user = jdbc.queryForObject("SELECT current_user", String.class);
        Long rows = jdbc.queryForObject("SELECT count(*) FROM signup_sessions", Long.class);

        assertThat(user).isEqualTo(PostgresTestDatabase.MEMBER_USER);
        assertThat(rows).isZero();
    }

    /**
     * 장소는 관리자 백엔드가 쓴다. 회원 백엔드는 읽기만 한다.
     * 권한이 잘못 들어가면 DELETE가 실제로 실행되므로 @Transactional로 되돌린다. 컨테이너를 다른 테스트와 같이 쓰기 때문이다.
     */
    @Test
    @Transactional
    @DisplayName("회원 백엔드 계정은 관리자 백엔드가 쓰는 테이블에 쓸 수 없다")
    void memberCannotWriteAdminOwnedTable() {
        assertPermissionDenied(() -> jdbc.update("DELETE FROM places"));
    }

    /** 관리자 테이블 5개는 관리자 인증 정보라 회원 백엔드는 읽지도 못한다. */
    @Test
    @DisplayName("회원 백엔드 계정은 관리자 계정 테이블을 조회할 수 없다")
    void memberCannotReadAdminAccounts() {
        assertPermissionDenied(() -> jdbc.queryForList("SELECT id FROM admin_accounts"));
    }

    /**
     * 회원 백엔드는 담당 파일 삭제 작업을 등록만 한다. 상태 갱신은 worker 몫이다.
     * 등록한 행은 테스트가 끝나면 되돌린다(@Transactional). 컨테이너를 다른 테스트와 같이 쓰기 때문이다.
     */
    @Test
    @Transactional
    @DisplayName("회원 백엔드 계정은 파일 삭제 작업을 등록할 수 있지만 상태를 바꿀 수 없다")
    void memberCanQueueButNotUpdateMediaDeletionJob() {
        UUID jobId = UUID.randomUUID();

        int inserted = jdbc.update("""
                INSERT INTO media_deletion_jobs (id, bucket_code, object_key, status, created_at, updated_at)
                VALUES (?, 'media', 'test/object', 'QUEUED', now(), now())
                """, jobId);

        assertThat(inserted).isEqualTo(1);
        assertPermissionDenied(() ->
                jdbc.update("UPDATE media_deletion_jobs SET status = 'RUNNING' WHERE id = ?", jobId));
    }

    /** 회원 백엔드는 현재 위치 동의를 더하고 종료만 기록한다. 지난 이력의 삭제는 worker 몫이다. 바뀌는 행이 없어도 권한은 확인된다. */
    @Test
    @DisplayName("회원 백엔드 계정은 현재 위치 동의 이력의 종료 컬럼만 고칠 수 있고 지울 수 없다")
    void memberCanOnlyEndLocationConsent() {
        assertThat(jdbc.update("""
                INSERT INTO account_location_consents (id, account_id, consent_code, version, accepted_at)
                SELECT uuidv7(), id, 'locationInformation', 'v', now() FROM accounts WHERE false
                """)).isZero();
        assertThat(jdbc.update("UPDATE account_location_consents SET ended_at = now(), end_reason = 'WITHDRAWN' WHERE false")).isZero();
        assertPermissionDenied(() -> jdbc.update("UPDATE account_location_consents SET version = 'v' WHERE false"));
        assertPermissionDenied(() -> jdbc.update("DELETE FROM account_location_consents WHERE false"));
    }

    private static void assertPermissionDenied(ThrowingCallable query) {
        assertThatThrownBy(query)
                .rootCause()
                .isInstanceOfSatisfying(SQLException.class, e ->
                        assertThat(e.getSQLState()).isEqualTo(INSUFFICIENT_PRIVILEGE));
    }
}

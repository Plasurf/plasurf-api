package com.plasurf.api.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Spring을 띄우는 테스트가 붙는 PostgreSQL. {@code @Import(PostgresTestDatabase.class)}로 쓴다.
 *
 * 컨테이너는 JVM 하나에 한 번만 띄우고 모든 테스트가 같이 쓴다. 끝나면 Testcontainers가 지운다.
 * 계정은 docker-compose.yml과 같다: plasurf_migrate로 스키마를 적용하고, 앱은 plasurf_member로 접속한다.
 *
 * 이유: 스키마의 원본은 plasurf-infra 서브모듈의 migrations/sql이다. 이 레포에 사본을 두지 않고 서브모듈 커밋을 그대로 적용한다.
 * 근거: CLAUDE.md "이 레포", plasurf-docs infrastructure/postgresql.md "접근과 권한"
 */
@TestConfiguration(proxyBeanMethods = false)
public class PostgresTestDatabase {

    /**
     * docker-compose.yml과 같은 이미지다. 바꿀 때 같이 바꾼다 (REVIEW.md R-12).
     * 주의: 태그와 digest를 같이 쓰면 Testcontainers가 공식 postgres 이미지인지 알아보지 못해서 직접 알려 준다.
     */
    static final DockerImageName IMAGE = DockerImageName.parse(
                    "postgres:18.7@sha256:64c8b0d31e4ab6ea665e8426ea406a94bf52de3c05b3a4a8bf713704eefa9328")
            .asCompatibleSubstituteFor("postgres");

    static final Path MIGRATIONS = Path.of("plasurf-infra/migrations/sql");
    static final Path GRANTS = Path.of("docker/postgres/flyway-callbacks");
    static final Path ROLES_SCRIPT = Path.of("docker/postgres/initdb/01-roles.sh");

    public static final String MIGRATE_USER = "plasurf_migrate";
    public static final String MEMBER_USER = "plasurf_member";

    // 테스트마다 새로 만드는 컨테이너의 비밀번호라 저장소에 둘 값이 없다.
    private static final String MIGRATE_PASSWORD = UUID.randomUUID().toString();
    private static final String MEMBER_PASSWORD = UUID.randomUUID().toString();

    private static final PostgreSQLContainer CONTAINER = startAndMigrate();

    /** 운영과 같은 환경 변수 이름으로 준다. spring.datasource.*로 주면 application.yml의 이름이 틀려도 테스트가 통과한다. */
    @Bean
    DynamicPropertyRegistrar postgresProperties() {
        return registry -> {
            registry.add("DB_URL", CONTAINER::getJdbcUrl);
            registry.add("DB_USERNAME", () -> MEMBER_USER);
            registry.add("DB_PASSWORD", () -> MEMBER_PASSWORD);
        };
    }

    /** 테스트 프레임워크 없이 {@code SpringApplication}으로 띄우는 테스트의 접속 정보. 컨텍스트를 테스트 안에서 닫을 때 쓴다. */
    public static List<String> arguments() {
        return List.of("--DB_URL=" + CONTAINER.getJdbcUrl(), "--DB_USERNAME=" + MEMBER_USER, "--DB_PASSWORD=" + MEMBER_PASSWORD);
    }

    /**
     * 스키마 소유 계정으로 붙는 JdbcTemplate.
     * 이유: 회원 계정은 관리자 백엔드가 쓰는 테이블(consent_document_versions 등)을 읽기만 한다(REVIEW.md E-01).
     *       그런 테이블의 테스트 데이터는 이 계정으로 넣고 지운다. 앱 코드 검증에는 쓰지 않는다.
     */
    public static JdbcTemplate migrateJdbc() {
        return new JdbcTemplate(new DriverManagerDataSource(CONTAINER.getJdbcUrl(), MIGRATE_USER, MIGRATE_PASSWORD));
    }

    private static PostgreSQLContainer startAndMigrate() {
        requireMigrations();

        PostgreSQLContainer container = new PostgreSQLContainer(IMAGE)
                .withDatabaseName("plasurf")
                .withUsername("postgres")
                // Spring 테스트 컨텍스트마다 연결 풀(5개)이 남는다. 기본 한도 100은 컨텍스트 20개에서 다 찼다(2026-12-25, 소셜 로그인 테스트를
                // 더하자 뒤 테스트 601건이 "remaining connection slots are reserved"로 실패). fsync=off는 컨테이너의 기본 명령을 그대로 둔 것이다.
                .withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=200")
                .withEnv("PLASURF_MIGRATE_PASSWORD", MIGRATE_PASSWORD)
                .withEnv("PLASURF_MEMBER_PASSWORD", MEMBER_PASSWORD)
                .withCopyFileToContainer(
                        MountableFile.forHostPath(ROLES_SCRIPT, 0755),
                        "/docker-entrypoint-initdb.d/01-roles.sh");
        container.start();

        Flyway.configure()
                .dataSource(container.getJdbcUrl(), MIGRATE_USER, MIGRATE_PASSWORD)
                .locations("filesystem:" + MIGRATIONS, "filesystem:" + GRANTS)
                .load()
                .migrate();
        return container;
    }

    /** 서브모듈을 받지 않으면 Flyway가 적용할 파일 없이 성공해서, 원인과 먼 곳에서 테스트가 깨진다. 여기서 먼저 멈춘다. */
    private static void requireMigrations() {
        try (Stream<Path> files = Files.list(MIGRATIONS)) {
            if (files.findAny().isEmpty()) {
                throw new IllegalStateException(MIGRATIONS + "가 비어 있다. git submodule update --init plasurf-infra");
            }
        } catch (IOException e) {
            throw new IllegalStateException(MIGRATIONS + "를 읽을 수 없다. git submodule update --init plasurf-infra", e);
        }
    }
}

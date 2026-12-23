package com.plasurf.api.auth.controller;

import static com.plasurf.api.support.FakeStorageServer.respond;
import static com.plasurf.api.support.FixedTestClock.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.web.RequestIdFilter;
import com.plasurf.api.support.FakeStorageServer;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 동의 문서 원문 조회를 실제 서버와 DB, 가짜 저장소 서버로 확인한다.
 * 기준: plasurf-docs design/api/authentication.md "동의 문서 원문 조회", design/api/openapi/member/signup.yaml getConsentDocument,
 *       design/data-model.md consent_document_versions(content_hash)
 * 저장소에 보내는 요청과 저장소별 실패는 CloudStorageLegalDocumentsTest가 본다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("동의 문서 원문 조회")
class ConsentDocumentControllerTest {

    /** BOM, CRLF, 앞뒤 공백, 이모지가 그대로 나가야 한다. */
    private static final String CONTENT = "\uFEFF  # 이용약관\r\n\r\n본문 🏄 \"따옴표\"\n\n ";
    private static final byte[] BYTES = CONTENT.getBytes(StandardCharsets.UTF_8);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(2);

    private static final FakeStorageServer STORAGE = new FakeStorageServer();

    @Value("${local.server.port}")
    int port;

    @Autowired
    HikariDataSource dataSource;

    // 회원 계정은 동의 문서를 읽기만 한다.
    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @DynamicPropertySource
    static void storage(DynamicPropertyRegistry registry) {
        registry.add("plasurf.storage.base-url", STORAGE::baseUrl);
        registry.add("plasurf.storage.legal-bucket", () -> "legal");
        registry.add("plasurf.storage.read-timeout", () -> READ_TIMEOUT.toSeconds() + "s");
    }

    @BeforeEach
    void prepare() {
        clear();
        STORAGE.behave(respond(200, BYTES));
    }

    @AfterEach
    void clear() {
        owner.update("DELETE FROM consent_document_versions");
    }

    @AfterAll
    static void stopStorage() {
        STORAGE.close();
    }

    @Test
    @DisplayName("200과 code, version, title, content를 주고, 원문은 저장된 그대로이며 1시간 공개 캐시다")
    void returnsContent() throws Exception {
        insert("terms", "2026-01", NOW.minus(Duration.ofDays(1)), NOW);
        AtomicReference<String> requested = new AtomicReference<>();
        STORAGE.behave(exchange -> {
            requested.set(exchange.getRequestURI().toString());
            respond(200, BYTES).handle(exchange);
        });

        HttpResponse<String> res = get("terms/2026-01");

        assertThat(res.statusCode()).isEqualTo(200);
        JsonNode body = json.readTree(res.body());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "version", "title", "content");
        assertThat(body.get("code").asString()).isEqualTo("terms");
        assertThat(body.get("version").asString()).isEqualTo("2026-01");
        assertThat(body.get("title").asString()).isEqualTo("이용약관");
        assertThat(body.get("content").asString().equals(CONTENT)).as("원문이 저장된 그대로다").isTrue();
        assertThat(res.headers().firstValue("Content-Type")).hasValue("application/json");
        assertThat(res.headers().allValues("Cache-Control")).containsExactly("public, max-age=3600");
        assertThat(res.headers().firstValue(RequestIdFilter.HEADER)).isPresent();
        assertThat(res.headers().allValues("Set-Cookie").isEmpty()).as("쿠키를 주지 않는다").isTrue();
        assertThat(requested.get()).isEqualTo("/storage/v1/b/legal/o/legal%2Fterms%2F2026-01.md?alt=media");
    }

    /** 공개 캐시가 한 사람의 응답을 다른 사람에게 주므로 인증 정보에 따라 달라지면 안 된다. */
    @Test
    @DisplayName("가입 쿠키, 로그인 쿠키, 잘못된 Bearer 토큰이 있어도 응답이 같다")
    void ignoresCredentials() throws Exception {
        insert("terms", "v1", NOW, NOW);

        HttpResponse<String> anonymous = get("terms/v1");
        HttpResponse<String> withCredentials = get("terms/v1", "Cookie", "plasurf_signup=wrong; plasurf_refresh=wrong",
                "Authorization", "Bearer wrong");

        assertThat(withCredentials.statusCode()).isEqualTo(200);
        assertThat(withCredentials.body().equals(anonymous.body())).as("본문이 같다").isTrue();
        assertThat(comparableHeaders(withCredentials)).isEqualTo(comparableHeaders(anonymous));
    }

    @Test
    @DisplayName("게시 시각이 지금과 같거나 지났으면 200, 1마이크로초라도 뒤면 404다")
    void checksPublishedAt() throws Exception {
        insert("terms", "now", NOW, NOW);
        insert("terms", "past", NOW.minusNanos(1_000), NOW.minusSeconds(1));
        insert("terms", "future", NOW.plusNanos(1_000), NOW.plusSeconds(1));

        assertThat(get("terms/now").statusCode()).isEqualTo(200);
        assertThat(get("terms/past").statusCode()).isEqualTo(200);
        assertError(get("terms/future"), 404, "NOT_FOUND");
    }

    @Test
    @DisplayName("적용 시작 전이거나 새 버전에 밀린 버전도 게시됐으면 200이다")
    void ignoresEffectiveAt() throws Exception {
        insert("terms", "old", NOW.minus(Duration.ofDays(300)), NOW.minus(Duration.ofDays(300)));
        insert("terms", "current", NOW.minus(Duration.ofDays(30)), NOW.minus(Duration.ofDays(30)));
        insert("terms", "upcoming", NOW.minus(Duration.ofDays(1)), NOW.plus(Duration.ofDays(30)));

        for (String version : List.of("old", "current", "upcoming")) {
            assertThat(get("terms/" + version).statusCode()).as(version).isEqualTo(200);
        }
    }

    @Test
    @DisplayName("코드나 버전이 없거나 대소문자가 다르면 404 NOT_FOUND다")
    void notFound() throws Exception {
        insert("terms", "v1", NOW, NOW);

        for (String path : List.of("terms/v2", "privacy/v1", "TERMS/v1", "terms/V1", "terms/v1%20", "%20/%20",
                "%EC%95%BD%EA%B4%80/v1", "terms/v1%0A", "terms/%25", "terms/'%20OR%201=1")) {
            assertError(get(path), 404, "NOT_FOUND");
        }
    }

    /** %00은 PostgreSQL이 문자열로 받지 않고, 깨진 UTF-8은 문자로 바꿀 수 없다. 어느 단계에서 걸러도 서버 오류가 되면 안 된다. */
    @Test
    @DisplayName("경로에 %00이나 깨진 UTF-8, 인코딩한 /가 있어도 4xx다")
    void rejectsOddPaths() throws Exception {
        for (String path : List.of("terms/%00", "%00/v1", "terms/v1%00", "terms/%FF", "terms/%ED%A0%80", "terms/a%2Fb")) {
            assertThat(get(path).statusCode()).as(path).isBetween(400, 499);
        }
    }

    /** 공개 캐시가 다른 출처의 CORS 헤더를 재사용하지 않게 한다. Origin 없이 받은 응답도 같은 캐시에 들어가므로 함께 본다. */
    @Test
    @DisplayName("허용 출처에서 불러도, 출처 없이 불러도 Vary: Origin이 있다")
    void variesByOrigin() throws Exception {
        insert("terms", "v1", NOW, NOW);

        HttpResponse<String> cors = get("terms/v1", "Origin", "http://web.test");
        HttpResponse<String> plain = get("terms/v1");

        assertThat(cors.statusCode()).isEqualTo(200);
        assertThat(cors.headers().firstValue("Access-Control-Allow-Origin")).hasValue("http://web.test");
        assertThat(cors.headers().allValues("Vary")).contains("Origin");
        assertThat(plain.headers().allValues("Vary")).contains("Origin");
    }

    @Test
    @DisplayName("원문이 없거나, 해시가 다르거나, UTF-8이 아니거나, 너무 크면 503이고 코드와 버전, 종류만 ERROR로 남긴다")
    void unusableContent(CapturedOutput output) throws Exception {
        byte[] notUtf8 = {'#', (byte) 0xFF, (byte) 0xFE};
        // 같은 문서의 적용 시각은 서로 달라야 한다(스키마의 UNIQUE).
        insert("terms", "missing", NOW, NOW);
        insert("terms", "changed", NOW, NOW.minusSeconds(1));
        insert("terms", "binary", NOW, NOW.minusSeconds(2), sha256(notUtf8));
        insert("terms", "large", NOW, NOW.minusSeconds(3));

        STORAGE.behave(respond(404, "No such object: legal/secret".getBytes(StandardCharsets.UTF_8)));
        assertError(get("terms/missing"), 503, "CONSENT_DOCUMENT_UNAVAILABLE");
        STORAGE.behave(respond(200, CONTENT.replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8)));
        assertError(get("terms/changed"), 503, "CONSENT_DOCUMENT_UNAVAILABLE");
        STORAGE.behave(respond(200, notUtf8));
        assertError(get("terms/binary"), 503, "CONSENT_DOCUMENT_UNAVAILABLE");
        STORAGE.behave(respond(200, new byte[1024 * 1024 + 1]));
        assertError(get("terms/large"), 503, "CONSENT_DOCUMENT_UNAVAILABLE");

        assertLogged(output, "ERROR", "code=terms, version=missing, reason=MISSING");
        assertLogged(output, "ERROR", "code=terms, version=changed, reason=HASH_MISMATCH");
        assertLogged(output, "ERROR", "code=terms, version=binary, reason=NOT_UTF8");
        assertLogged(output, "ERROR", "code=terms, version=large, reason=TOO_LARGE");
        assertNotLogged(output, "이용약관");
        assertNotLogged(output, "No such object");
    }

    @Test
    @DisplayName("저장소가 오류로 답하면 503이고, 요청 헤더와 저장소 응답은 로그에 없다")
    void storageError(CapturedOutput output) throws Exception {
        insert("terms", "v1", NOW, NOW);
        STORAGE.behave(respond(500, "backend-detail".getBytes(StandardCharsets.UTF_8)));

        assertError(get("terms/v1", "Authorization", "Bearer secret-header"), 503, "CONSENT_DOCUMENT_UNAVAILABLE");

        assertLogged(output, "WARN", "code=terms, version=v1, reason=HTTP_500");
        assertNotLogged(output, "backend-detail");
        assertNotLogged(output, "secret-header");
    }

    @Test
    @DisplayName("저장소가 본문 도중에 멈춰도 제한 시간 안에 503이다")
    void hangingStorage() throws Exception {
        insert("terms", "v1", NOW, NOW);
        STORAGE.behave(STORAGE.hangInBody(BYTES));
        long started = System.nanoTime();

        HttpResponse<String> res = get("terms/v1");

        assertError(res, 503, "CONSENT_DOCUMENT_UNAVAILABLE");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isBetween(READ_TIMEOUT, READ_TIMEOUT.plusSeconds(4));
    }

    /** 저장소 장애가 연결 풀을 비워 다른 API로 번지지 않게 한다. */
    @Test
    @DisplayName("저장소를 기다리는 동안 DB 연결을 쥐고 있지 않다")
    void releasesConnectionWhileReading() throws Exception {
        insert("terms", "v1", NOW, NOW);
        AtomicInteger active = new AtomicInteger(-1);
        STORAGE.behave(exchange -> {
            active.set(dataSource.getHikariPoolMXBean().getActiveConnections());
            respond(200, BYTES).handle(exchange);
        });

        assertThat(get("terms/v1").statusCode()).isEqualTo(200);

        assertThat(active).hasValue(0);
    }

    @Test
    @DisplayName("DB 조회가 실패하면 503 CONSENT_DOCUMENT_UNAVAILABLE이고 요청 값은 로그에 없다")
    void databaseError(CapturedOutput output) throws Exception {
        // 조회 권한을 잠시 거둬 실제 쿼리 실패를 만든다. 다른 테스트가 같은 DB를 쓰므로 반드시 되돌린다.
        owner.execute("REVOKE SELECT ON consent_document_versions FROM " + PostgresTestDatabase.MEMBER_USER);
        try {
            assertError(get("terms/requested-value"), 503, "CONSENT_DOCUMENT_UNAVAILABLE");
        } finally {
            owner.execute("GRANT SELECT ON consent_document_versions TO " + PostgresTestDatabase.MEMBER_USER);
        }

        assertLogged(output, "WARN", "동의 문서 버전을 조회하지 못했다");
        assertNotLogged(output, "requested-value");
    }

    private void assertError(HttpResponse<String> res, int status, String code) {
        assertThat(res.statusCode()).as(res.uri().getRawPath()).isEqualTo(status);
        JsonNode body = json.readTree(res.body());
        assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.get("message").asString().isBlank()).isFalse();
        assertThat(body.get("requestId").asString()).isEqualTo(res.headers().firstValue(RequestIdFilter.HEADER).orElseThrow());
        assertThat(res.headers().allValues("Cache-Control")).containsExactly("private, no-store");
    }

    /** 실패해도 로그 원문이 테스트 결과에 찍히지 않게 참과 거짓만 비교한다. */
    private static void assertLogged(CapturedOutput output, String level, String text) {
        assertThat(output.getAll().lines().anyMatch(line -> line.contains(level) && line.contains(text))).as(level + " " + text).isTrue();
    }

    private static void assertNotLogged(CapturedOutput output, String text) {
        assertThat(output.getAll().contains(text)).as("로그에 없어야 한다: " + text).isFalse();
    }

    /** 요청마다 달라지는 값을 뺀 응답 헤더 */
    private static Map<String, List<String>> comparableHeaders(HttpResponse<String> res) {
        Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.putAll(res.headers().map());
        headers.remove(RequestIdFilter.HEADER);
        headers.remove("Date");
        return headers;
    }

    private HttpResponse<String> get(String path, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/consent-documents/" + path))
                .timeout(Duration.ofSeconds(10)).GET();
        if (headers.length > 0) {
            request.headers(headers);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void insert(String code, String version, Instant publishedAt, Instant effectiveAt) throws Exception {
        insert(code, version, publishedAt, effectiveAt, sha256(BYTES));
    }

    private void insert(String code, String version, Instant publishedAt, Instant effectiveAt, byte[] hash) {
        owner.update("""
                INSERT INTO consent_document_versions
                    (consent_code, version, title, content_key, content_hash, published_at, effective_at)
                VALUES (?, ?, '이용약관', ?, ?, ?, ?)
                """,
                code, version, "legal/" + code + "/" + version + ".md", hash, Timestamp.from(publishedAt), Timestamp.from(effectiveAt));
    }

    private static byte[] sha256(byte[] bytes) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(bytes);
    }
}

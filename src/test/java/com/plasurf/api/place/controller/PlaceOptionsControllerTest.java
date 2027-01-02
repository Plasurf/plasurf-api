package com.plasurf.api.place.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 장소 분류와 저장 아이콘 조회 API를 실제 DB와 HTTP로 확인한다.
 * 기준: plasurf-docs design/api/places-and-records.md "장소 분류와 저장 아이콘 조회"(PR #15),
 *       design/api/openapi/member/places.yaml getPlaceOptions, PlaceOptions, common.yaml PlaceCategory,
 *       design/api/README.md "기본 주소와 인증"(공용 조회), "세션 오류와 재시도"(공용 경로의 삭제된 프로필 JWT는 409)
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("장소 분류와 저장 아이콘 조회 API")
class PlaceOptionsControllerTest {

    static final Instant NOW = FixedTestClock.NOW;
    private static final String OPTIONS = "/api/v1/place-options";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @BeforeEach
    void setUp() {
        clear();
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("로그인 없이 200이고, 응답은 categories와 savedPlaceIcons 두 필드다. 200에는 Cache-Control이 없다(OpenAPI 200 헤더는 X-Request-Id뿐)")
    void openWithoutLogin() throws Exception {
        insertCategory("cafe", "카페", "coffee", 0, true);

        HttpResponse<String> res = get(null);

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("X-Request-Id")).isPresent();
        assertThat(res.headers().firstValue("Cache-Control")).isEmpty();
        JsonNode body = json.readTree(res.body());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("categories", "savedPlaceIcons");
        JsonNode category = body.get("categories").get(0);
        assertThat(category.propertyNames()).containsExactlyInAnyOrder("code", "name", "iconCode");
        assertThat(category.get("code").asString()).isEqualTo("cafe");
        assertThat(category.get("name").asString()).isEqualTo("카페");
        assertThat(category.get("iconCode").asString()).isEqualTo("coffee");
    }

    /** 같은 sort_order 안에서 code 순서를 보려고 넣는 순서와 이름 순서를 code 순서와 다르게 한다. */
    @Test
    @DisplayName("활성 분류만 sort_order 오름차순, 같으면 code 오름차순으로 준다")
    void activeCategoriesInOrder() throws Exception {
        insertCategory("park", "가 공원", "tree", 2, true);
        insertCategory("museum", "나 박물관", "museum", 1, true);
        insertCategory("bar", "다 술집", "glass", 1, true);
        insertCategory("closed", "라 비활성", "x", 0, false);
        insertCategory("art", "마 미술관", "palette", 1, true);

        JsonNode categories = json.readTree(get(null).body()).get("categories");

        assertThat(codes(categories)).containsExactly("art", "bar", "museum", "park");
    }

    @Test
    @DisplayName("활성 분류가 없으면 categories는 빈 배열이고 저장 아이콘은 그대로 준다")
    void noActiveCategory() throws Exception {
        insertCategory("closed", "비활성", "x", 0, false);

        JsonNode body = json.readTree(get(null).body());

        assertThat(body.get("categories").isArray()).isTrue();
        assertThat(body.get("categories").size()).isZero();
        assertThat(body.get("savedPlaceIcons").size()).isEqualTo(4);
    }

    @Test
    @DisplayName("저장 아이콘은 coffee(커피), heart(하트), star(별), flag(깃발) 순서의 { code, label }이다")
    void savedPlaceIcons() throws Exception {
        JsonNode icons = json.readTree(get(null).body()).get("savedPlaceIcons");

        List<String> pairs = new ArrayList<>();
        icons.forEach(icon -> {
            assertThat(icon.propertyNames()).containsExactlyInAnyOrder("code", "label");
            pairs.add(icon.get("code").asString() + ":" + icon.get("label").asString());
        });
        assertThat(pairs).containsExactly("coffee:커피", "heart:하트", "star:별", "flag:깃발");
    }

    @Test
    @DisplayName("유효한 회원 토큰을 보내도 같은 응답이다")
    void sameForMember() throws Exception {
        insertCategory("cafe", "카페", "coffee", 0, true);
        UUID account = insertAccount();
        UUID profile = insertProfile(account);

        HttpResponse<String> anonymous = get(null);
        HttpResponse<String> member = get(bearer(account, profile));

        assertThat(member.statusCode()).isEqualTo(200);
        assertThat(json.readTree(member.body())).isEqualTo(json.readTree(anonymous.body()));
    }

    @Test
    @DisplayName("보낸 토큰이 잘못됐으면 공용 경로여도 401 AUTHENTICATION_REQUIRED")
    void rejectsInvalidToken() throws Exception {
        assertError(get("Bearer not-a-token"), 401, "AUTHENTICATION_REQUIRED");
        assertError(get("Basic abc"), 401, "AUTHENTICATION_REQUIRED");
    }

    @Test
    @DisplayName("삭제된 프로필의 토큰을 보내면 공용 경로여도 409 PROFILE_UNAVAILABLE")
    void rejectsDeletedProfileToken() throws Exception {
        UUID account = insertAccount();
        insertProfile(account);
        UUID deleted = insertProfile(account, false);
        jdbc.update("UPDATE profiles SET status = 'DELETED', username = NULL, visibility = NULL, deleted_at = ? WHERE id = ?", ts(NOW), deleted);

        assertError(get(bearer(account, deleted)), 409, "PROFILE_UNAVAILABLE");
    }

    private static List<String> codes(JsonNode categories) {
        List<String> codes = new ArrayList<>();
        categories.forEach(category -> codes.add(category.get("code").asString()));
        return codes;
    }

    private HttpResponse<String> get(String authorization) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + OPTIONS)).GET();
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String bearer(UUID account, UUID profile) {
        return "Bearer " + issuer.issue(account, UUID.randomUUID(), profile, 1, NOW, NOW.plus(Duration.ofDays(1))).value();
    }

    /** 실패해도 응답 본문이 찍히지 않게 고정 설명을 쓴다(PR #30 리뷰). */
    private void assertError(HttpResponse<String> res, int status, String code) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
        assertThat(json.readTree(res.body()).get("code").asString()).as("오류 코드").isEqualTo(code);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
    }

    private UUID insertAccount() {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts (id, email, email_verified_at, status, created_at, updated_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?)",
                id, id + "@example.com", ts(NOW), ts(NOW), ts(NOW));
        return id;
    }

    private UUID insertProfile(UUID account) {
        return insertProfile(account, true);
    }

    private UUID insertProfile(UUID account, boolean isDefault) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', ?, ?, 'PUBLIC', ?, ?)", id, account, isDefault, "u" + id.toString().substring(24), ts(NOW), ts(NOW));
        return id;
    }

    /** 분류는 관리자 백엔드가 쓰는 테이블이라 회원 계정은 읽기만 한다. 스키마 소유 계정으로 넣는다. */
    private void insertCategory(String code, String name, String iconCode, int sortOrder, boolean active) {
        owner.update("INSERT INTO place_categories (id, code, name, icon_code, sort_order, active, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", UUID.randomUUID(), code, name, iconCode, sortOrder, active, ts(NOW), ts(NOW));
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void clear() {
        owner.update("DELETE FROM place_category_assignments");
        owner.update("DELETE FROM place_categories");
        jdbc.update("DELETE FROM member_refresh_tokens");
        jdbc.update("DELETE FROM member_sessions");
        jdbc.update("DELETE FROM profiles");
        jdbc.update("DELETE FROM accounts");
    }
}

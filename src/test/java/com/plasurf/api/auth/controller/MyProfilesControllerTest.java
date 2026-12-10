package com.plasurf.api.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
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
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 내 계정의 프로필 목록. 토큰과 계정, 토큰 프로필 판단(401, 409)은 MemberPrincipalResolver 쪽 테스트가 자세히 본다.
 * 여기서는 목록의 범위(내 활성 프로필만), 순서, 항목 모양(nickname, photo null과 MediaRef)과 헤더를 실제 DB로 확인한다.
 * 기준: plasurf-docs design/api/authentication.md "내 계정의 프로필 목록 조회"(PR #9), design/api/openapi/member/profiles.yaml listMyProfiles,
 *       AccountProfile, design/api/places-and-records.md MediaRef(accessPath는 /api/v1 뒤 경로)
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, MyProfilesControllerTest.TestBeans.class})
@DisplayName("내 계정의 프로필 목록 API")
class MyProfilesControllerTest {

    static final Instant NOW = Instant.parse("2026-12-11T03:00:00Z");
    private static final String PROFILES = "/api/v1/me/profiles";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @TestConfiguration(proxyBeanMethods = false)
    static class TestBeans {
        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }

    @BeforeEach
    void setUp() {
        clear();
    }

    @AfterEach
    void tearDown() {
        clear();
    }

    @Test
    @DisplayName("기본 프로필이 나중에 만들어졌어도 먼저, 나머지는 만든 순서다. 삭제된 프로필과 남의 프로필은 없다")
    void listsActiveProfilesInOrder() throws Exception {
        UUID account = insertAccount();
        UUID second = insertProfile(account, false, "ACTIVE", NOW.minus(Duration.ofDays(2)), null);
        UUID third = insertProfile(account, false, "ACTIVE", NOW.minus(Duration.ofDays(1)), "셋째");
        UUID main = insertProfile(account, true, "ACTIVE", NOW, "기본");
        insertProfile(account, false, "DELETED", NOW.minus(Duration.ofDays(3)), null);
        insertProfile(insertAccount(), true, "ACTIVE", NOW.minus(Duration.ofDays(5)), null);

        HttpResponse<String> res = get(bearer(account, third));

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        JsonNode items = json.readTree(res.body()).get("items");
        assertThat(ids(items)).containsExactly(main.toString(), second.toString(), third.toString());
        assertThat(items.get(0).get("isDefault").asBoolean()).isTrue();
        assertThat(items.get(1).get("isDefault").asBoolean()).isFalse();
        assertThat(items.get(0).get("nickname").asString()).isEqualTo("기본");
        assertThat(items.get(1).get("nickname").isNull()).as("닉네임이 없으면 null").isTrue();
        assertThat(items.get(1).get("photo").isNull()).as("사진이 없으면 null").isTrue();
        assertThat(items.get(0).get("username").asString()).isNotBlank();
        assertThat(items.get(0).propertyNames()).containsExactlyInAnyOrder("id", "username", "nickname", "photo", "isDefault");
    }

    @Test
    @DisplayName("사진이 있으면 { id, accessPath: /profiles/{profileId}/photo/{mediaId} }다")
    void includesPhotoRef() throws Exception {
        UUID account = insertAccount();
        UUID profile = insertProfile(account, true, "ACTIVE", NOW, null);
        UUID media = insertMedia(profile);
        jdbc.update("UPDATE profiles SET photo_media_id = ? WHERE id = ?", media, profile);

        JsonNode photo = json.readTree(get(bearer(account, profile)).body()).get("items").get(0).get("photo");

        assertThat(photo.get("id").asString()).isEqualTo(media.toString());
        assertThat(photo.get("accessPath").asString()).isEqualTo("/profiles/" + profile + "/photo/" + media);
    }

    /** 무작위 UUID면 정렬 없이도 우연히 맞을 수 있어(PR #44 리뷰) 고정 UUID를 큰 것부터 넣는다. */
    @Test
    @DisplayName("같은 시각에 만든 프로필은 id 오름차순으로 고정된다")
    void breaksTiesById() throws Exception {
        UUID account = insertAccount();
        UUID main = insertProfile(account, true, "ACTIVE", NOW, null);
        List<UUID> others = List.of(UUID.fromString("00000000-0000-7000-8000-000000000003"),
                UUID.fromString("00000000-0000-7000-8000-000000000002"), UUID.fromString("00000000-0000-7000-8000-000000000001"));
        others.forEach(id -> insertProfile(id, account, false, "ACTIVE", NOW.minus(Duration.ofDays(1)), null));

        List<String> listed = ids(json.readTree(get(bearer(account, main)).body()).get("items"));

        assertThat(listed).containsExactly(main.toString(), others.get(2).toString(), others.get(1).toString(), others.get(0).toString());
    }

    @Test
    @DisplayName("토큰이 없으면 401, 토큰의 프로필이 삭제됐으면 409")
    void followsMemberRules() throws Exception {
        UUID account = insertAccount();
        insertProfile(account, true, "ACTIVE", NOW, null);
        UUID deleted = insertProfile(account, false, "DELETED", NOW, null);

        assertError(get(null), 401, "AUTHENTICATION_REQUIRED");
        assertError(get(bearer(account, deleted)), 409, "PROFILE_UNAVAILABLE");
    }

    private static List<String> ids(JsonNode items) {
        List<String> ids = new ArrayList<>();
        items.forEach(item -> ids.add(item.get("id").asString()));
        return ids;
    }

    private HttpResponse<String> get(String authorization) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + PROFILES)).GET();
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

    private UUID insertProfile(UUID account, boolean isDefault, String status, Instant createdAt, String nickname) {
        return insertProfile(UUID.randomUUID(), account, isDefault, status, createdAt, nickname);
    }

    private UUID insertProfile(UUID id, UUID account, boolean isDefault, String status, Instant createdAt, String nickname) {
        boolean active = status.equals("ACTIVE");
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, nickname, visibility, deleted_at, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                id, account, status, isDefault, active ? "u" + id.toString().substring(24) : null, active ? nickname : null,
                active ? "PUBLIC" : null, active ? null : ts(NOW), ts(createdAt), ts(createdAt));
        return id;
    }

    private UUID insertMedia(UUID ownerProfile) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO media (id, owner_profile_id, storage_key, content_type, size_bytes, status, upload_expires_at, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'image/webp', 1024, 'READY', ?, ?, ?)", id, ownerProfile, "profiles/" + id, ts(NOW), ts(NOW), ts(NOW));
        return id;
    }

    private static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    private void clear() {
        jdbc.update("UPDATE profiles SET photo_media_id = NULL");
        owner.update("DELETE FROM media");
        jdbc.update("DELETE FROM member_refresh_tokens");
        jdbc.update("DELETE FROM member_sessions");
        jdbc.update("DELETE FROM profiles");
        jdbc.update("DELETE FROM accounts");
    }
}

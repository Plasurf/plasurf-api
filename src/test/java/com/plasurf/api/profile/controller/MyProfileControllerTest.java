package com.plasurf.api.profile.controller;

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
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
 * 내 프로필 조회. 토큰과 계정 판단(401, 409)은 MemberPrincipalResolver 쪽 테스트가 자세히 본다.
 * 여기서는 응답 모양, 관계 수의 범위, restricted 판정, 토큰 프로필 기준과 헤더를 실제 DB로 확인한다.
 * 기준: plasurf-docs design/api/profiles.md "내 프로필 조회", "프로필 응답 형식"의 MyProfile 행(PR #12),
 *       design/api/openapi/member/profiles.yaml getMyProfile, MyProfile, policies/product-policy.md "저장 수와 관계 수"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, MyProfileControllerTest.TestBeans.class})
@DisplayName("내 프로필 조회 API")
class MyProfileControllerTest {

    static final Instant NOW = Instant.parse("2026-12-11T03:00:00Z");
    private static final String PROFILE = "/api/v1/me/profile";

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    /** 볼 수 없는 상대가 되는 이유 */
    enum Hidden { DELETED_PROFILE, WITHDRAWAL_PENDING_ACCOUNT, RESTRICTED_PROFILE, BLOCKED_BY_ME, BLOCKED_ME }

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
    @DisplayName("새 프로필은 닉네임, 소개, 사진이 null이고 관계 수 0, 두 canView는 true, version은 문자열 1이다")
    void returnsDefaultShape() throws Exception {
        UUID account = insertAccount();
        UUID profile = insertProfile(account, true);

        HttpResponse<String> res = get(bearer(account, profile));

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
        JsonNode body = json.readTree(res.body());
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("id", "username", "nickname", "photo", "bio", "visibility",
                "canViewSavedPlaces", "canViewConnections", "followerCount", "followingCount", "version", "isDefault", "restricted");
        assertThat(body.get("id").asString()).isEqualTo(profile.toString());
        assertThat(body.get("username").asString()).isEqualTo(username(profile));
        assertThat(body.get("nickname").isNull()).isTrue();
        assertThat(body.get("bio").isNull()).isTrue();
        assertThat(body.get("photo").isNull()).isTrue();
        assertThat(body.get("visibility").asString()).isEqualTo("public");
        assertThat(body.get("canViewSavedPlaces").asBoolean()).isTrue();
        assertThat(body.get("canViewConnections").asBoolean()).isTrue();
        assertThat(body.get("followerCount").isIntegralNumber()).isTrue();
        assertThat(body.get("followerCount").asInt()).isZero();
        assertThat(body.get("followingCount").asInt()).isZero();
        assertThat(body.get("version").isString()).isTrue();
        assertThat(body.get("version").asString()).isEqualTo("1");
        assertThat(body.get("isDefault").asBoolean()).isTrue();
        assertThat(body.get("restricted").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("닉네임, 소개, 사진, 비공개 설정, 내용 버전을 그대로 반영한다")
    void returnsFilledFields() throws Exception {
        UUID account = insertAccount();
        UUID profile = insertProfile(account, true);
        UUID media = insertMedia(profile);
        jdbc.update("UPDATE profiles SET nickname = '닉', bio = '소개글', visibility = 'PRIVATE', content_version = 7, photo_media_id = ? "
                + "WHERE id = ?", media, profile);

        JsonNode body = body(account, profile);

        assertThat(body.get("nickname").asString()).isEqualTo("닉");
        assertThat(body.get("bio").asString()).isEqualTo("소개글");
        assertThat(body.get("visibility").asString()).isEqualTo("private");
        assertThat(body.get("version").asString()).isEqualTo("7");
        assertThat(body.get("photo").get("id").asString()).isEqualTo(media.toString());
        assertThat(body.get("photo").get("accessPath").asString()).isEqualTo("/profiles/" + profile + "/photo/" + media);
    }

    @Test
    @DisplayName("팔로워와 팔로잉을 방향대로 센다. 남들끼리의 팔로우는 세지 않는다")
    void countsByDirection() throws Exception {
        UUID account = insertAccount();
        UUID me = insertProfile(account, true);
        UUID first = insertOther();
        UUID second = insertOther();
        follow(first, me);
        follow(second, me);
        follow(me, first);
        follow(first, second);

        JsonNode body = body(account, me);

        assertThat(body.get("followerCount").asInt()).isEqualTo(2);
        assertThat(body.get("followingCount").asInt()).isEqualTo(1);
    }

    /** 차단은 팔로우를 함께 지우지만(data-model.md profile_blocks), 관계 행이 남아 있어도 세지 않는지 본다. */
    @ParameterizedTest
    @EnumSource(Hidden.class)
    @DisplayName("볼 수 없는 상대와의 관계는 양쪽 수에서 빠진다")
    void excludesHiddenCounterparts(Hidden reason) throws Exception {
        UUID account = insertAccount();
        UUID me = insertProfile(account, true);
        UUID visible = insertOther();
        UUID hidden = insertOther();
        follow(visible, me);
        follow(me, visible);
        follow(hidden, me);
        follow(me, hidden);
        switch (reason) {
            case DELETED_PROFILE -> jdbc.update("UPDATE profiles SET status = 'DELETED', is_default = false, username = NULL, "
                    + "visibility = NULL, deleted_at = ? WHERE id = ?", ts(NOW), hidden);
            case WITHDRAWAL_PENDING_ACCOUNT -> jdbc.update("UPDATE accounts SET status = 'WITHDRAWAL_PENDING', "
                    + "withdrawal_requested_at = ?, purge_after = ? WHERE id = (SELECT account_id FROM profiles WHERE id = ?)",
                    ts(NOW), ts(NOW.plus(Duration.ofDays(30))), hidden);
            case RESTRICTED_PROFILE -> restrict("PROFILE", hidden, hidden, null);
            case BLOCKED_BY_ME -> block(me, hidden);
            case BLOCKED_ME -> block(hidden, me);
        }

        JsonNode body = body(account, me);

        assertThat(body.get("followerCount").asInt()).isEqualTo(1);
        assertThat(body.get("followingCount").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("상대의 종료된 제한, 상대 게시글 제한, 나와 무관한 차단은 관계 수를 줄이지 않는다")
    void keepsCounterpartsThatAreVisible() throws Exception {
        UUID account = insertAccount();
        UUID me = insertProfile(account, true);
        UUID other = insertOther();
        UUID third = insertOther();
        follow(other, me);
        restrict("PROFILE", other, other, NOW);
        restrict("POST", UUID.randomUUID(), other, null);
        block(other, third);

        assertThat(body(account, me).get("followerCount").asInt()).isEqualTo(1);
    }

    @Test
    @DisplayName("종료되지 않은 프로필 노출 제한이 있으면 restricted가 참이다")
    void marksRestricted() throws Exception {
        UUID account = insertAccount();
        UUID me = insertProfile(account, true);
        restrict("PROFILE", me, me, null);

        assertThat(body(account, me).get("restricted").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("종료된 제한, 게시글 제한, 다른 프로필의 제한은 restricted가 아니다")
    void ignoresOtherRestrictions() throws Exception {
        UUID account = insertAccount();
        UUID me = insertProfile(account, true);
        restrict("PROFILE", me, me, NOW);
        restrict("POST", me, me, null);
        UUID other = insertOther();
        restrict("PROFILE", other, other, null);

        assertThat(body(account, me).get("restricted").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("다른 프로필로 전환한 토큰이면 그 프로필을 돌려준다")
    void followsTokenProfile() throws Exception {
        UUID account = insertAccount();
        UUID main = insertProfile(account, true);
        UUID second = insertProfile(account, false);
        follow(insertOther(), main);

        JsonNode body = body(account, second);

        assertThat(body.get("id").asString()).isEqualTo(second.toString());
        assertThat(body.get("isDefault").asBoolean()).isFalse();
        assertThat(body.get("followerCount").asInt()).isZero();
    }

    @Test
    @DisplayName("토큰이 없으면 401, 토큰의 프로필이 삭제됐으면 409")
    void followsMemberRules() throws Exception {
        UUID account = insertAccount();
        insertProfile(account, true);
        UUID deleted = insertProfile(account, false);
        jdbc.update("UPDATE profiles SET status = 'DELETED', username = NULL, visibility = NULL, deleted_at = ? WHERE id = ?",
                ts(NOW), deleted);

        assertError(get(null), 401, "AUTHENTICATION_REQUIRED");
        assertError(get(bearer(account, deleted)), 409, "PROFILE_UNAVAILABLE");
    }

    private JsonNode body(UUID account, UUID profile) throws Exception {
        HttpResponse<String> res = get(bearer(account, profile));
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
        return json.readTree(res.body());
    }

    private HttpResponse<String> get(String authorization) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + PROFILE)).GET();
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

    private UUID insertProfile(UUID account, boolean isDefault) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', ?, ?, 'PUBLIC', ?, ?)", id, account, isDefault, username(id), ts(NOW), ts(NOW));
        return id;
    }

    /** 다른 계정의 기본 프로필 */
    private UUID insertOther() {
        return insertProfile(insertAccount(), true);
    }

    private static String username(UUID profile) {
        return "u" + profile.toString().substring(24);
    }

    private void follow(UUID follower, UUID followed) {
        jdbc.update("INSERT INTO follows (follower_profile_id, followed_profile_id, created_at) VALUES (?, ?, ?)",
                follower, followed, ts(NOW));
    }

    private void block(UUID blocker, UUID blocked) {
        jdbc.update("INSERT INTO profile_blocks (blocker_profile_id, blocked_profile_id, created_at) VALUES (?, ?, ?)",
                blocker, blocked, ts(NOW));
    }

    /** 노출 제한은 관리자 백엔드가 쓰는 테이블이라 스키마 소유 계정으로 넣는다. */
    private void restrict(String targetType, UUID target, UUID subject, Instant endedAt) {
        UUID admin = UUID.randomUUID();
        owner.update("INSERT INTO admin_accounts (id, email, password_hash, status, created_at, updated_at) "
                + "VALUES (?, ?, 'x', 'ACTIVE', ?, ?)", admin, admin + "@example.com", ts(NOW), ts(NOW));
        owner.update("INSERT INTO moderation_actions (id, target_type, target_id, subject_profile_id, action_type, reason_text, "
                        + "actor_admin_id, created_at, ended_at, retain_until) "
                        + "VALUES (?, ?, ?, ?, 'RESTRICT_VISIBILITY', '테스트', ?, ?, ?, ?)",
                UUID.randomUUID(), targetType, target, subject, admin, ts(NOW),
                endedAt == null ? null : ts(endedAt), endedAt == null ? null : ts(endedAt.plus(Duration.ofDays(1))));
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
        owner.update("DELETE FROM moderation_actions");
        owner.update("DELETE FROM admin_accounts");
        jdbc.update("DELETE FROM follows");
        jdbc.update("DELETE FROM profile_blocks");
        jdbc.update("UPDATE profiles SET photo_media_id = NULL");
        owner.update("DELETE FROM media");
        jdbc.update("DELETE FROM profiles");
        jdbc.update("DELETE FROM accounts");
    }
}

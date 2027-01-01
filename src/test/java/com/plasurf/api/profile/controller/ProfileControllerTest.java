package com.plasurf.api.profile.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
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
import tools.jackson.databind.node.ObjectNode;

/**
 * 다른 프로필 조회를 실제 DB와 HTTP로 확인한다. 판정 조각(ProfileViewSql)의 세부는 추천 프로필 테스트도 함께 본다.
 * 기준: plasurf-docs design/api/profiles.md "다른 프로필 조회"(PR #18), "프로필 응답 형식",
 *       design/api/openapi/member/profiles.yaml getProfile, ProfileView, policies/product-policy.md "프로필 기본 정보와 관계 목록", "저장 수와 관계 수"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("다른 프로필 조회 API")
class ProfileControllerTest {

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private SocialFixture f;
    private UUID me;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        f.clear();
        me = f.member();
    }

    @AfterEach
    void tearDown() {
        f.clear();
    }

    private HttpResponse<String> get(UUID viewer, UUID target) throws Exception {
        return f.send("GET", "/profiles/" + target, f.bearer(viewer), null);
    }

    private JsonNode view(UUID target) throws Exception {
        HttpResponse<String> res = get(me, target);
        assertThat(res.statusCode()).isEqualTo(200);
        return f.body(res);
    }

    private void fill(UUID profile) {
        jdbc.update("UPDATE profiles SET nickname = '닉네임', bio = '소개', content_version = 7 WHERE id = ?", profile);
    }

    @Test
    @DisplayName("공개 프로필은 ProfileView 전체를 주고 두 canView는 true, version은 문자열이다. 헤더는 private, no-store다")
    void publicProfile() throws Exception {
        UUID target = f.member();
        fill(target);
        UUID media = f.media(target);
        f.follow(me, target, false);
        f.follow(target, f.member(), false);
        f.follow(target, me, false);

        HttpResponse<String> res = get(me, target);

        assertThat(res.statusCode()).isEqualTo(200);
        f.assertNoStore(res);
        JsonNode body = f.body(res);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("id", "username", "nickname", "photo", "bio", "visibility",
                "canViewSavedPlaces", "canViewConnections", "followerCount", "followingCount", "version");
        assertThat(body.get("id").asString()).isEqualTo(target.toString());
        assertThat(body.get("username").asString()).isEqualTo(SocialFixture.username(target));
        assertThat(body.get("nickname").asString()).isEqualTo("닉네임");
        assertThat(body.get("photo").get("id").asString()).isEqualTo(media.toString());
        assertThat(body.get("photo").get("accessPath").asString()).isEqualTo("/profiles/" + target + "/photo/" + media);
        assertThat(body.get("bio").asString()).isEqualTo("소개");
        assertThat(body.get("visibility").asString()).isEqualTo("public");
        assertThat(body.get("canViewSavedPlaces").asBoolean()).isTrue();
        assertThat(body.get("canViewConnections").asBoolean()).isTrue();
        assertThat(body.get("followerCount").asLong()).isEqualTo(1);
        assertThat(body.get("followingCount").asLong()).isEqualTo(2);
        assertThat(body.get("version").isString()).isTrue();
        assertThat(body.get("version").asString()).isEqualTo("7");
    }

    @Test
    @DisplayName("비공개 프로필은 팔로워가 아니면 bio와 visibility는 주고 두 canView는 false, 관계 수는 null이다. 팔로워면 다 연다")
    void privateProfile() throws Exception {
        UUID target = f.privateMember();
        fill(target);
        f.follow(target, f.member(), false);

        JsonNode stranger = view(target);
        assertThat(stranger.get("bio").asString()).isEqualTo("소개");
        assertThat(stranger.get("visibility").asString()).isEqualTo("private");
        assertThat(stranger.get("canViewSavedPlaces").asBoolean()).isFalse();
        assertThat(stranger.get("canViewConnections").asBoolean()).isFalse();
        assertThat(stranger.get("followerCount").isNull()).isTrue();
        assertThat(stranger.get("followingCount").isNull()).isTrue();
        assertThat(stranger.get("version").asString()).isEqualTo("7");

        f.follow(me, target, false);
        JsonNode follower = view(target);
        assertThat(follower.get("canViewSavedPlaces").asBoolean()).isTrue();
        assertThat(follower.get("canViewConnections").asBoolean()).isTrue();
        assertThat(follower.get("followerCount").asLong()).isEqualTo(1);
        assertThat(follower.get("followingCount").asLong()).isEqualTo(1);
    }

    @Test
    @DisplayName("어느 방향이든 차단 관계면 200으로 기본 정보만 주고 bio와 visibility는 null, 두 canView는 false, 관계 수는 null이다")
    void blockedEitherWay() throws Exception {
        UUID blockedByMe = f.member();
        UUID blockedMe = f.member();
        for (UUID target : List.of(blockedByMe, blockedMe)) {
            fill(target);
            f.media(target);
            f.follow(target, f.member(), false);
        }
        f.block(me, blockedByMe);
        f.block(blockedMe, me);

        for (UUID target : List.of(blockedByMe, blockedMe)) {
            JsonNode body = view(target);
            assertThat(body.get("id").asString()).isEqualTo(target.toString());
            assertThat(body.get("username").asString()).isEqualTo(SocialFixture.username(target));
            assertThat(body.get("nickname").asString()).isEqualTo("닉네임");
            assertThat(body.get("photo").get("id").isString()).isTrue();
            assertThat(body.get("bio").isNull()).isTrue();
            assertThat(body.get("visibility").isNull()).isTrue();
            assertThat(body.get("canViewSavedPlaces").asBoolean()).isFalse();
            assertThat(body.get("canViewConnections").asBoolean()).isFalse();
            assertThat(body.get("followerCount").isNull()).isTrue();
            assertThat(body.get("followingCount").isNull()).isTrue();
        }
    }

    @Test
    @DisplayName("관계 수에는 숨김 프로필과 나와 차단 관계인 프로필을 넣지 않고 나 자신은 넣는다")
    void countsExcludeHidden() throws Exception {
        UUID target = f.member();
        UUID deleted = f.member();
        UUID restricted = f.member();
        UUID withdrawing = f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC");
        UUID blocked = f.member();
        for (UUID follower : List.of(me, f.member(), deleted, restricted, withdrawing, blocked)) {
            f.follow(follower, target, false);
        }
        f.deleteProfile(deleted);
        f.restrict(restricted, null);
        f.block(me, blocked);

        assertThat(view(target).get("followerCount").asLong()).isEqualTo(2);
    }

    @Test
    @DisplayName("자기 자신을 열면 GET /me/profile에서 isDefault와 restricted만 뺀 값이다. 노출 제한 중이어도 200이다")
    void self() throws Exception {
        fill(me);
        f.media(me);
        f.setVisibility(me, "PRIVATE");
        f.follow(f.member(), me, false);
        f.restrict(me, null);

        JsonNode mine = f.body(f.send("GET", "/me/profile", f.bearer(me), null));
        HttpResponse<String> res = get(me, me);

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(mine.get("restricted").asBoolean()).isTrue();
        ObjectNode expected = (ObjectNode) mine;
        expected.remove(List.of("isDefault", "restricted"));
        assertThat(f.body(res)).isEqualTo(expected);
        assertThat(f.body(res).get("canViewConnections").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("없거나 삭제, 계정 비활성, 노출 제한 중인 프로필은 404이고 끝난 노출 제한은 200이다")
    void hidden() throws Exception {
        UUID deleted = f.member();
        f.deleteProfile(deleted);
        UUID withdrawing = f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC");
        UUID restricted = f.member();
        f.restrict(restricted, null);
        UUID ended = f.member();
        f.restrict(ended, FixedTestClock.NOW.minusSeconds(60));

        for (UUID target : List.of(UUID.randomUUID(), deleted, withdrawing, restricted)) {
            f.assertError(get(me, target), 404, "NOT_FOUND");
        }
        assertThat(get(me, ended).statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("프로필 사진의 프로필 ID나 이미지 ID가 UUID가 아니면 400이다")
    void photoRejectsBadIds() throws Exception {
        f.assertError(f.send("GET", "/profiles/xyz/photo/" + UUID.randomUUID(), f.bearer(me), null), 400, "VALIDATION_FAILED");
        f.assertError(f.send("GET", "/profiles/" + UUID.randomUUID() + "/photo/xyz", f.bearer(me), null), 400, "VALIDATION_FAILED");
    }

    @Test
    @DisplayName("토큰이 없으면 경로 ID가 잘못돼도 401, 토큰이 있고 경로 ID가 UUID가 아니면 400이다")
    void memberRules() throws Exception {
        f.assertError(f.send("GET", "/profiles/xyz", null, null), 401, "AUTHENTICATION_REQUIRED");
        f.assertError(f.send("GET", "/profiles/xyz", f.bearer(me), null), 400, "VALIDATION_FAILED");
    }
}

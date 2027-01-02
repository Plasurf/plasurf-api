package com.plasurf.api.social.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static com.plasurf.api.social.controller.SocialFixture.ts;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import com.plasurf.api.common.token.AccessTokenIssuer;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;

/** 기준: plasurf-docs design/api/profiles.md "팔로워와 팔로잉 목록 조회", openapi member/profiles.yaml listProfileConnections */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("팔로워와 팔로잉 목록 API")
class ProfileConnectionsControllerTest {

    @Value("${local.server.port}")
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    AccessTokenIssuer issuer;

    private SocialFixture f;
    private UUID me;
    private UUID target;

    @BeforeEach
    void setUp() {
        f = new SocialFixture(port, jdbc, issuer);
        f.clear();
        me = f.member();
        target = f.member();
    }

    @AfterEach
    void tearDown() {
        f.clear();
    }

    private void follow(UUID follower, UUID followed, Instant at) {
        jdbc.update("INSERT INTO follows (follower_profile_id, followed_profile_id, created_at) VALUES (?, ?, ?)", follower, followed, ts(at));
    }

    private HttpResponse<String> get(UUID viewer, Object profile, String query) throws Exception {
        return f.send("GET", "/profiles/" + profile + "/connections" + query, f.bearer(viewer), null);
    }

    private List<UUID> ids(UUID viewer, UUID profile, String direction) throws Exception {
        List<UUID> ids = f.allItems(viewer, "/profiles/" + profile + "/connections?direction=" + direction, 1).stream()
                .map(item -> UUID.fromString(item.get("id").asString())).toList();
        assertThat(ids).doesNotHaveDuplicates();
        return ids;
    }

    @ParameterizedTest
    @ValueSource(strings = {"followers", "following"})
    @DisplayName("방향마다 팔로우한 시각 내림차순, 같으면 상대 프로필 ID 내림차순이고 동률이 페이지 경계에 걸려도 이어진다")
    void ordersByFollowTime(String direction) throws Exception {
        boolean followers = direction.equals("followers");
        UUID newest = f.member();
        List<UUID> tied = Stream.of(f.member(), f.member(), f.member())
                .sorted(Comparator.comparing(UUID::toString).reversed()).toList();
        for (UUID other : Stream.concat(tied.stream(), Stream.of(newest)).toList()) {
            Instant at = other.equals(newest) ? NOW : NOW.minusSeconds(10);
            if (followers) {
                follow(other, target, at);
            } else {
                follow(target, other, at);
            }
        }
        // 반대 방향의 관계는 섞이지 않는다.
        UUID opposite = f.member();
        follow(followers ? target : opposite, followers ? opposite : target, NOW);

        assertThat(ids(me, target, direction)).containsExactly(newest, tied.get(0), tied.get(1), tied.get(2));
    }

    @ParameterizedTest
    @ValueSource(strings = {"followers", "following"})
    @DisplayName("볼 수 없는 상대는 빼고, 목록 항목 수는 프로필의 관계 수와 같다")
    void matchesProfileCounts(String direction) throws Exception {
        boolean followers = direction.equals("followers");
        UUID visible = f.member();
        UUID hiddenList = f.privateMember();
        UUID ended = f.member();
        UUID blocked = f.member();
        UUID blocking = f.member();
        UUID restricted = f.member();
        UUID leaving = f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC");
        UUID deleted = f.member();
        for (UUID other : List.of(me, visible, hiddenList, ended, blocked, blocking, restricted, leaving, deleted)) {
            if (followers) {
                follow(other, target, NOW);
            } else {
                follow(target, other, NOW);
            }
        }
        f.block(me, blocked);
        f.block(blocking, me);
        f.restrict(restricted, null);
        f.restrict(ended, NOW.minusSeconds(1));
        // 열람자 자신은 노출 제한 중이어도 상대의 목록과 수에 들어간다.
        f.restrict(me, null);
        f.deleteProfile(deleted);

        List<UUID> listed = ids(me, target, direction);

        assertThat(listed).containsExactlyInAnyOrder(me, visible, hiddenList, ended);
        JsonNode view = f.body(f.send("GET", "/profiles/" + target, f.bearer(me), null));
        assertThat(view.get(followers ? "followerCount" : "followingCount").asLong()).isEqualTo(listed.size());
    }

    @Test
    @DisplayName("내 목록은 비공개이고 노출 제한 중이어도 열리고 항목 수가 내 프로필의 관계 수와 같다")
    void ownListsMatchMyProfile() throws Exception {
        f.setVisibility(me, "PRIVATE");
        UUID follower = f.member();
        UUID followed = f.member();
        UUID blocked = f.member();
        follow(follower, me, NOW);
        follow(me, followed, NOW);
        follow(blocked, me, NOW);
        f.block(me, blocked);
        f.restrict(me, null);

        assertThat(ids(me, me, "followers")).containsExactly(follower);
        assertThat(ids(me, me, "following")).containsExactly(followed);
        JsonNode mine = f.body(f.send("GET", "/me/profile", f.bearer(me), null));
        assertThat(mine.get("followerCount").asLong()).isEqualTo(1);
        assertThat(mine.get("followingCount").asLong()).isEqualTo(1);
    }

    @Test
    @DisplayName("비공개 프로필의 목록은 승인된 팔로워만 열고, 차단 관계면 공개여도 403이다")
    void enforcesListAccess() throws Exception {
        UUID open = f.member();
        assertThat(f.body(get(me, open, "?direction=followers")).get("items")).isEmpty();

        f.setVisibility(target, "PRIVATE");
        f.request(me, target, "PENDING");
        f.assertError(get(me, target, "?direction=followers"), 403, "FORBIDDEN");
        f.follow(me, target, false);
        assertThat(get(me, target, "?direction=followers").statusCode()).isEqualTo(200);

        UUID blocked = f.member();
        UUID blocking = f.member();
        f.block(me, blocked);
        f.block(blocking, me);
        f.assertError(get(me, blocked, "?direction=following"), 403, "FORBIDDEN");
        f.assertError(get(me, blocking, "?direction=following"), 403, "FORBIDDEN");
    }

    @Test
    @DisplayName("없거나 노출 제한, 삭제, 탈퇴 예약인 프로필은 팔로워여도 404이고 차단보다 먼저다")
    void hidesUnavailableProfile() throws Exception {
        UUID restricted = f.member();
        UUID leaving = f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC");
        UUID deleted = f.member();
        follow(me, restricted, NOW);
        f.restrict(restricted, null);
        f.block(restricted, me);
        f.deleteProfile(deleted);

        for (UUID hidden : List.of(restricted, leaving, deleted, UUID.randomUUID())) {
            f.assertError(get(me, hidden, "?direction=followers"), 404, "NOT_FOUND");
        }
    }

    @Test
    @DisplayName("인증, limit, direction, cursor, 프로필, 열람 권한 순서로 검사한다")
    void checksInOrder() throws Exception {
        UUID unknown = UUID.randomUUID();
        f.setVisibility(target, "PRIVATE");

        f.assertError(f.send("GET", "/profiles/" + unknown + "/connections?limit=0", null, null), 401, "AUTHENTICATION_REQUIRED");
        f.assertError(get(me, unknown, "?limit=0&direction=followers&cursor=x"), 400, "VALIDATION_FAILED");
        for (String query : List.of("?cursor=x", "?direction=&cursor=x", "?direction=FOLLOWERS", "?direction=followers&direction=followers")) {
            f.assertError(get(me, unknown, query), 400, "VALIDATION_FAILED");
        }
        f.assertError(get(me, unknown, "?direction=followers&cursor=x"), 400, "INVALID_CURSOR");
        f.assertError(get(me, target, "?direction=followers&cursor=x"), 400, "INVALID_CURSOR");
    }

    @Test
    @DisplayName("커서는 프로필, 방향, 열람 프로필에 묶인다")
    void bindsCursor() throws Exception {
        UUID other = f.member();
        follow(other, target, NOW);
        follow(f.member(), target, NOW);
        String cursor = f.body(get(me, target, "?direction=followers&limit=1")).get("nextCursor").asString();

        f.assertError(get(me, target, "?direction=following&cursor=" + cursor), 400, "INVALID_CURSOR");
        f.assertError(get(me, other, "?direction=followers&cursor=" + cursor), 400, "INVALID_CURSOR");
        f.assertError(get(other, target, "?direction=followers&cursor=" + cursor), 400, "INVALID_CURSOR");
    }
}

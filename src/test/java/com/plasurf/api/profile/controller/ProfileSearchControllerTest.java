package com.plasurf.api.profile.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.social.controller.SocialFixture;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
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

/** 기준: plasurf-docs design/api/profiles.md "프로필 검색", openapi member/profiles.yaml searchProfiles */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("프로필 검색 API")
class ProfileSearchControllerTest {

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

    private UUID named(String username) {
        return named(f.member(), username);
    }

    private UUID named(UUID profile, String username) {
        jdbc.update("UPDATE profiles SET username = ? WHERE id = ?", username, profile);
        return profile;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private HttpResponse<String> get(String query) throws Exception {
        return f.send("GET", "/profiles" + query, f.bearer(me), null);
    }

    private List<String> usernames(String q) throws Exception {
        HttpResponse<String> res = get("?q=" + encode(q));
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(200);
        f.assertNoStore(res);
        return f.body(res).get("items").valueStream().map(item -> item.get("username").asString()).toList();
    }

    @Test
    @DisplayName("사용자명 앞부분이 일치하는 프로필을 코드 포인트 순서로 주고 비공개와 현재 프로필은 넣되 닉네임은 찾지 않는다")
    void matchesUsernamePrefix() throws Exception {
        named("koha");
        named("koh_a");
        named("koh1");
        named("koh.a");
        named(f.privateMember(), "koh");
        named(me, "koh_me");
        named("akoh");
        UUID nickname = named("someone");
        jdbc.update("UPDATE profiles SET nickname = 'koh' WHERE id = ?", nickname);

        assertThat(usernames("  KOH ")).containsExactly("koh", "koh.a", "koh1", "koh_a", "koh_me", "koha");
    }

    @Test
    @DisplayName("결과는 ProfileRef이고 페이지를 이어 읽어도 빠지거나 겹치지 않는다")
    void pagesThroughAll() throws Exception {
        UUID first = named("koh");
        UUID second = named("koh_a");
        UUID third = named("koha");
        UUID photo = f.media(first);

        List<JsonNode> items = f.allItems(me, "/profiles?q=koh", 1);

        assertThat(items).extracting(item -> item.get("id").asString())
                .containsExactly(first.toString(), second.toString(), third.toString());
        assertThat(items.getFirst().propertyNames()).containsExactlyInAnyOrder("id", "username", "nickname", "photo");
        assertThat(items.getFirst().get("photo").toString()).contains(photo.toString());
    }

    @Test
    @DisplayName("어느 방향이든 차단, 노출 제한, 삭제, 탈퇴 예약 프로필은 빼고 끝난 제한은 넣는다")
    void excludesUnavailable() throws Exception {
        f.block(me, named("koh_blocked"));
        f.block(named("koh_blocking"), me);
        f.restrict(named("koh_restricted"), null);
        f.restrict(named("koh_ended"), NOW.minusSeconds(1));
        named(f.profile(f.account("WITHDRAWAL_PENDING"), "PUBLIC"), "koh_leaving");
        f.deleteProfile(named("koh_deleted"));

        assertThat(usernames("koh")).containsExactly("koh_ended");
    }

    @Test
    @DisplayName("밑줄과 퍼센트는 글자 그대로 찾고, 사용자명에 없는 글자는 오류가 아니라 빈 결과다")
    void treatsQueryLiterally() throws Exception {
        named("ko_x");
        named("koax");
        named("kx");

        assertThat(usernames("ko_")).containsExactly("ko_x");
        for (String q : List.of("%", "k%", "ko\\", "한글", "ko x", "ko\u0000", "Ko")) {
            assertThat(usernames(q)).as(q).isEmpty();
        }
    }

    @Test
    @DisplayName("q가 없거나 비었거나 30자를 넘거나 여러 번이면 400이고 30자는 된다")
    void rejectsBadQuery() throws Exception {
        assertThat(usernames("a".repeat(30))).isEmpty();
        assertThat(usernames("😀".repeat(30))).isEmpty();
        for (String query : List.of("", "?q=", "?q=%20%09", "?q=" + "a".repeat(31), "?q=a&q=a")) {
            f.assertError(get(query), 400, "VALIDATION_FAILED");
        }
    }

    @Test
    @DisplayName("인증, limit, q, cursor 순서로 검사한다")
    void checksInOrder() throws Exception {
        f.assertError(f.send("GET", "/profiles?limit=0", null, null), 401, "AUTHENTICATION_REQUIRED");
        f.assertError(get("?limit=0&q=a&cursor=x"), 400, "VALIDATION_FAILED");
        f.assertError(get("?cursor=x"), 400, "VALIDATION_FAILED");
        f.assertError(get("?q=a&cursor=x"), 400, "INVALID_CURSOR");
    }

    @ParameterizedTest
    @ValueSource(strings = {"other", "viewer", "nul", "empty", "tooLong"})
    @DisplayName("다른 검색어나 프로필의 커서, 사용자명일 수 없는 값을 담은 커서는 400 INVALID_CURSOR다")
    void bindsCursor(String change) throws Exception {
        named("koh");
        named("koha");
        String cursor = f.body(get("?q=koh&limit=1")).get("nextCursor").asString();

        HttpResponse<String> res = switch (change) {
            case "other" -> get("?q=ko&cursor=" + cursor);
            case "viewer" -> f.send("GET", "/profiles?q=koh&cursor=" + cursor, f.bearer(f.member()), null);
            default -> {
                String json = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
                String username = switch (change) {
                    case "nul" -> "koh\\u0000";
                    case "empty" -> "";
                    default -> "k".repeat(31);
                };
                String forged = json.replace("\"username\":\"koh\"", "\"username\":\"" + username + "\"");
                assertThat(forged).isNotEqualTo(json);
                yield get("?q=koh&cursor=" + Base64.getUrlEncoder().withoutPadding().encodeToString(forged.getBytes(StandardCharsets.UTF_8)));
            }
        };

        f.assertError(res, 400, "INVALID_CURSOR");
    }
}

package com.plasurf.api.social.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.token.AccessTokenIssuer;
import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.HeldLock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.net.http.HttpResponse;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 팔로우 시작과 차단이 잠금을 기다리는 사이 행위자가 쓸 수 없게 된 경우를 확인한다.
 * 기준: plasurf-docs design/data-model.md "profile_blocks"(같은 순서로 잠그고 다시 확인), design/data-lifecycle.md "프로필 삭제",
 * design/api/authentication.md "계정 탈퇴 예약"(확정되면 기존 세션과 Access JWT를 무효화), design/api/README.md의 401 SESSION_UNAVAILABLE과 409 PROFILE_UNAVAILABLE
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("팔로우 시작과 차단의 행위자 재확인")
class RelationshipActorRecheckTest {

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

    @ParameterizedTest(name = "{0}")
    @CsvSource({"공개 프로필 팔로우, /me/follows/, PUBLIC", "비공개 프로필 팔로우 요청, /me/follows/, PRIVATE", "차단, /me/blocks/, PUBLIC"})
    @DisplayName("기다리는 사이 내 프로필이 지워지면 409 PROFILE_UNAVAILABLE이고 관계와 알림을 만들지 않는다")
    void deletedWhileWaiting(String name, String path, String visibility) throws Exception {
        f.setVisibility(target, visibility);

        f.assertError(sendWhile("UPDATE profiles SET status = 'DELETED', is_default = false, username = NULL, nickname = NULL, visibility = NULL, "
                + "deleted_at = now() WHERE id = '" + me + "'", path), 409, "PROFILE_UNAVAILABLE");

        assertNothingCreated();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"공개 프로필 팔로우, /me/follows/, PUBLIC", "비공개 프로필 팔로우 요청, /me/follows/, PRIVATE", "차단, /me/blocks/, PUBLIC"})
    @DisplayName("기다리는 사이 계정이 탈퇴 예약되면 401 SESSION_UNAVAILABLE이고 관계와 알림을 만들지 않는다")
    void withdrawnWhileWaiting(String name, String path, String visibility) throws Exception {
        f.setVisibility(target, visibility);

        f.assertError(sendWhile("UPDATE profiles SET updated_at = now() WHERE id = '" + me + "'; UPDATE accounts SET status = 'WITHDRAWAL_PENDING', "
                + "withdrawal_requested_at = now(), purge_after = now() + interval '30 days' WHERE id = (SELECT account_id FROM profiles WHERE id = '"
                + me + "')", path), 401, "SESSION_UNAVAILABLE");

        assertNothingCreated();
    }

    /** change를 커밋하지 않은 채 요청을 보내 잠금 앞에 세운 뒤 커밋한다. */
    private HttpResponse<String> sendWhile(String change, String path) throws Exception {
        String bearer = f.bearer(me);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor(); HeldLock lock = HeldLock.on(change)) {
            Future<HttpResponse<String>> response = pool.submit(() -> f.send("PUT", path + target, bearer, null));
            lock.awaitWaiters(1);
            lock.commit();
            return response.get();
        }
    }

    private void assertNothingCreated() {
        assertThat(f.following(me, target)).isFalse();
        assertThat(f.requests(me, target, "PENDING")).isZero();
        assertThat(f.blocking(me, target)).isFalse();
        assertThat(f.allNotifications()).isZero();
    }
}

package com.plasurf.api.social.controller;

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
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 관계 API 테스트와 다른 프로필 조회 테스트(profile.controller.ProfileControllerTest)가 같이 쓰는 데이터 준비와 HTTP 호출.
 * 같은 준비 코드가 여러 클래스에 반복돼 한 곳에 둔다. 알림, 추천 테스트의 도우미와 같은 SQL이다.
 */
public final class SocialFixture {

    public static final Instant NOW = FixedTestClock.NOW;

    private final int port;
    private final JdbcTemplate jdbc;
    private final AccessTokenIssuer issuer;
    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private final HttpClient http = HttpClient.newHttpClient();
    public final JsonMapper json = JsonMapper.builder().build();
    private UUID admin;

    public SocialFixture(int port, JdbcTemplate jdbc, AccessTokenIssuer issuer) {
        this.port = port;
        this.jdbc = jdbc;
        this.issuer = issuer;
    }

    // ---- 데이터 준비

    /** 활성 계정의 공개 프로필 */
    public UUID member() {
        return profile(account("ACTIVE"), "PUBLIC");
    }

    /** 활성 계정의 비공개 프로필 */
    public UUID privateMember() {
        return profile(account("ACTIVE"), "PRIVATE");
    }

    /** @param status ACTIVE가 아니면 탈퇴 예약 상태로 넣는다(WITHDRAWAL_PENDING) */
    public UUID account(String status) {
        UUID id = UUID.randomUUID();
        boolean withdrawing = !status.equals("ACTIVE");
        jdbc.update("INSERT INTO accounts (id, email, email_verified_at, status, withdrawal_requested_at, purge_after, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                id, id + "@example.com", ts(NOW), status, withdrawing ? ts(NOW) : null,
                withdrawing ? ts(NOW.plus(Duration.ofDays(30))) : null, ts(NOW), ts(NOW));
        return id;
    }

    /** 계정의 첫 프로필이면 기본 프로필로 넣는다. */
    public UUID profile(UUID account, String visibility) {
        UUID id = UUID.randomUUID();
        Integer existing = jdbc.queryForObject("SELECT count(*) FROM profiles WHERE account_id = ?", Integer.class, account);
        jdbc.update("INSERT INTO profiles (id, account_id, status, is_default, username, nickname, visibility, created_at, updated_at) "
                + "VALUES (?, ?, 'ACTIVE', ?, ?, ?, ?, ?, ?)", id, account, existing == 0, username(id), "닉" + username(id), visibility, ts(NOW), ts(NOW));
        return id;
    }

    public static String username(UUID profile) {
        return "u" + profile.toString().substring(24);
    }

    public void deleteProfile(UUID profile) {
        jdbc.update("UPDATE profiles SET status = 'DELETED', is_default = false, username = NULL, nickname = NULL, visibility = NULL, "
                + "deleted_at = ? WHERE id = ?", ts(NOW), profile);
    }

    public void setVisibility(UUID profile, String visibility) {
        jdbc.update("UPDATE profiles SET visibility = ? WHERE id = ?", visibility, profile);
    }

    public void block(UUID blocker, UUID blocked) {
        block(blocker, blocked, NOW);
    }

    public void block(UUID blocker, UUID blocked, Instant at) {
        jdbc.update("INSERT INTO profile_blocks (blocker_profile_id, blocked_profile_id, created_at) VALUES (?, ?, ?)", blocker, blocked, ts(at));
    }

    public boolean blocking(UUID blocker, UUID blocked) {
        return count("SELECT count(*) FROM profile_blocks WHERE blocker_profile_id = ? AND blocked_profile_id = ?", blocker, blocked) == 1;
    }

    public Instant blockedAt(UUID blocker, UUID blocked) {
        return jdbc.queryForObject("SELECT created_at FROM profile_blocks WHERE blocker_profile_id = ? AND blocked_profile_id = ?",
                Timestamp.class, blocker, blocked).toInstant();
    }

    /** @param closeFriendAt 친한 친구 지정 시각. 지정하지 않았으면 null */
    public void follow(UUID follower, UUID followed, Instant closeFriendAt) {
        jdbc.update("INSERT INTO follows (follower_profile_id, followed_profile_id, close_friend_at, created_at) VALUES (?, ?, ?, ?)",
                follower, followed, closeFriendAt == null ? null : ts(closeFriendAt), ts(NOW.minus(Duration.ofDays(1))));
    }

    public void follow(UUID follower, UUID followed, boolean closeFriend) {
        follow(follower, followed, closeFriend ? NOW : null);
    }

    public UUID request(UUID requester, UUID target, String status) {
        return request(UUID.randomUUID(), requester, target, status, NOW.minus(Duration.ofHours(1)));
    }

    public UUID request(UUID id, UUID requester, UUID target, String status, Instant createdAt) {
        boolean pending = status.equals("PENDING");
        jdbc.update("INSERT INTO follow_requests (id, requester_profile_id, target_profile_id, status, created_at, resolved_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", id, requester, target, status, ts(createdAt), pending ? null : ts(createdAt));
        return id;
    }

    public UUID notification(UUID recipient, UUID actor, String kind, UUID request, Instant readAt) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO notifications (id, recipient_profile_id, actor_profile_id, kind, follow_request_id, created_at, read_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)", id, recipient, actor, kind, request, ts(NOW.minus(Duration.ofHours(1))), readAt == null ? null : ts(readAt));
        return id;
    }

    /**
     * 노출 제한은 관리자 백엔드가 쓰는 테이블이라 회원 계정은 읽기만 한다. 스키마 소유 계정으로 넣는다.
     *
     * @param endedAt 끝난 제한이면 종료 시각, 진행 중이면 null
     */
    public void restrict(UUID profile, Instant endedAt) {
        if (admin == null) {
            admin = UUID.randomUUID();
            owner.update("INSERT INTO admin_accounts (id, email, password_hash, status, created_at, updated_at, activated_at) "
                    + "VALUES (?, ?, 'x', 'ACTIVE', ?, ?, ?)", admin, admin + "@admin.example.com", ts(NOW), ts(NOW), ts(NOW));
        }
        owner.update("INSERT INTO moderation_actions (id, target_type, target_id, subject_profile_id, action_type, reason_text, actor_admin_id, "
                        + "created_at, ended_at, retain_until) VALUES (?, 'PROFILE', ?, ?, 'RESTRICT_VISIBILITY', '테스트', ?, ?, ?, ?)",
                UUID.randomUUID(), profile, profile, admin, ts(NOW.minus(Duration.ofDays(2))),
                endedAt == null ? null : ts(endedAt), endedAt == null ? null : ts(endedAt.plus(Duration.ofDays(90))));
    }

    /** 대상의 노출 제한 상태. 종료 시각 뒤 90일인 보관 기한까지 있어야 ENDED다. */
    public List<String> restrictionStates(UUID targetId) {
        return jdbc.queryForList("SELECT CASE WHEN ended_at IS NULL AND retain_until IS NULL THEN 'ACTIVE' "
                + "WHEN retain_until = ended_at + interval '90 days' THEN 'ENDED' ELSE 'BROKEN' END "
                + "FROM moderation_actions WHERE target_id = ?", String.class, targetId);
    }

    public UUID media(UUID ownerProfile) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO media (id, owner_profile_id, storage_key, content_type, size_bytes, status, upload_expires_at, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'image/webp', 1024, 'READY', ?, ?, ?)", id, ownerProfile, "profiles/" + id, ts(NOW), ts(NOW), ts(NOW));
        jdbc.update("UPDATE profiles SET photo_media_id = ? WHERE id = ?", id, ownerProfile);
        return id;
    }

    // ---- DB 확인

    public boolean following(UUID follower, UUID followed) {
        return count("SELECT count(*) FROM follows WHERE follower_profile_id = ? AND followed_profile_id = ?", follower, followed) == 1;
    }

    public Map<String, Object> followRow(UUID follower, UUID followed) {
        return jdbc.queryForMap("SELECT close_friend_at, created_at FROM follows WHERE follower_profile_id = ? AND followed_profile_id = ?",
                follower, followed);
    }

    public long requests(UUID requester, UUID target, String status) {
        return count("SELECT count(*) FROM follow_requests WHERE requester_profile_id = ? AND target_profile_id = ? AND status = ?",
                requester, target, status);
    }

    public Map<String, Object> requestRow(UUID id) {
        return jdbc.queryForMap("SELECT status, resolved_at FROM follow_requests WHERE id = ?", id);
    }

    /** 받은 알림 전체(kind, actor_profile_id, follow_request_id, created_at, read_at) */
    public List<Map<String, Object>> notificationsOf(UUID recipient) {
        return jdbc.queryForList("SELECT kind, actor_profile_id, follow_request_id, created_at, read_at FROM notifications "
                + "WHERE recipient_profile_id = ? ORDER BY created_at", recipient);
    }

    public long allNotifications() {
        return count("SELECT count(*) FROM notifications");
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0 : value;
    }

    // ---- HTTP

    public String bearer(UUID profile) {
        UUID account = jdbc.queryForObject("SELECT account_id FROM profiles WHERE id = ?", UUID.class, profile);
        return "Bearer " + issuer.issue(account, UUID.randomUUID(), profile, 1, NOW, NOW.plus(Duration.ofDays(1))).value();
    }

    /**
     * @param authorization 없으면 null
     * @param body JSON 본문. 없으면 null
     */
    public HttpResponse<String> send(String method, String path, String authorization, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        if (authorization != null) {
            builder.header("Authorization", authorization);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    public JsonNode body(HttpResponse<String> res) {
        return json.readTree(res.body());
    }

    /**
     * 커서를 따라 끝까지 읽은 항목 전체. 같은 커서나 이미 받은 항목이 다시 나오거나, 다음 커서가 있는데 항목이 없거나,
     * 한 페이지가 limit보다 많으면 바로 실패한다.
     * 이유: 커서 조건이 깨져 같은 페이지가 반복되면 끝나지 않는 반복이 되고, 테스트가 실패하지 않고 멈춘다. 커서 문자열만 보면
     *       매번 다른 커서로 같은 항목을 주는 회귀에서 멈춘다(PR #70 리뷰, 2026-12-12 재현). 페이지마다 새 항목이 하나는 있어야 하므로
     *       데이터 수만큼만 돌고 반드시 끝난다.
     *
     * @param path 조회 조건이 있으면 쿼리까지 넣은 경로
     */
    public List<JsonNode> allItems(UUID viewer, String path, int limit) throws Exception {
        Set<JsonNode> items = new LinkedHashSet<>();
        Set<String> cursors = new HashSet<>();
        String authorization = bearer(viewer);
        String next = path + (path.contains("?") ? "&" : "?") + "limit=" + limit;
        String cursor = null;
        do {
            HttpResponse<String> res = send("GET", cursor == null ? next : next + "&cursor=" + cursor, authorization, null);
            assertThat(res.statusCode()).as(path).isEqualTo(200);
            JsonNode page = body(res);
            assertThat(page.get("items").size()).as("한 페이지가 limit보다 많다: " + path).isLessThanOrEqualTo(limit);
            for (JsonNode item : page.get("items")) {
                assertThat(items.add(item)).as("이미 받은 항목이 다시 나왔다: " + path).isTrue();
            }
            cursor = page.get("nextCursor").isNull() ? null : page.get("nextCursor").asString();
            assertThat(cursor == null || cursors.add(cursor)).as("같은 커서가 다시 나왔다: " + path).isTrue();
            assertThat(cursor == null || !page.get("items").isEmpty()).as("항목이 없는데 다음 커서가 있다: " + path).isTrue();
        } while (cursor != null);
        return List.copyOf(items);
    }

    /** 실패해도 응답 본문이 찍히지 않게 고정 설명을 쓴다(PR #30 리뷰). */
    public void assertError(HttpResponse<String> res, int status, String code) {
        assertThat(res.statusCode()).as("상태 코드").isEqualTo(status);
        assertThat(json.readTree(res.body()).get("code").asString()).as("오류 코드").isEqualTo(code);
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
    }

    public void assertNoStore(HttpResponse<String> res) {
        assertThat(res.headers().firstValue("Cache-Control")).contains("private, no-store");
    }

    public static Timestamp ts(Instant instant) {
        return Timestamp.from(instant);
    }

    public void clear() {
        jdbc.update("DELETE FROM notifications");
        jdbc.update("DELETE FROM follow_requests");
        jdbc.update("DELETE FROM follows");
        jdbc.update("DELETE FROM profile_blocks");
        owner.update("DELETE FROM moderation_actions");
        owner.update("DELETE FROM admin_accounts");
        jdbc.update("UPDATE profiles SET photo_media_id = NULL");
        owner.update("DELETE FROM media");
        jdbc.update("DELETE FROM member_refresh_tokens");
        jdbc.update("DELETE FROM member_sessions");
        jdbc.update("DELETE FROM profiles");
        jdbc.update("DELETE FROM accounts");
        admin = null;
    }
}

package com.plasurf.api.social.repository;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 성립한 팔로우(follows)와 관계를 바꾸기 전에 거는 프로필 잠금.
 * 근거: plasurf-docs design/data-model.md "follows", "profile_blocks"(팔로우 생성, 요청 승인과 차단은 두 프로필에 같은 순서로 잠금을 걸고
 *       관계를 다시 확인한다), design/api/social.md "대상 확인과 반복 요청"(plasurf-docs PR #19)
 */
@Repository
@RequiredArgsConstructor
public class FollowRepository {

    /**
     * 두 프로필 행을 id 순서로 잠근다. ORDER BY와 잠금을 한 문장에 두면 PostgreSQL은 정렬한 순서대로 잠근다.
     * FOR NO KEY UPDATE인 이유: 다른 트랜잭션이 이 프로필을 참조하는 행(알림, 기록 등)을 넣을 때 외래키 확인이 FOR KEY SHARE를 거는데,
     * FOR UPDATE는 그것과 충돌하고 FOR NO KEY UPDATE는 충돌하지 않는다. 관계 작업끼리는 서로 막힌다.
     */
    private static final String LOCK_PAIR = "SELECT id FROM profiles WHERE id IN (?, ?) ORDER BY id FOR NO KEY UPDATE";
    private static final String INSERT = "INSERT INTO follows (follower_profile_id, followed_profile_id, created_at) VALUES (?, ?, ?) "
            + "ON CONFLICT (follower_profile_id, followed_profile_id) DO NOTHING";
    private static final String DELETE = "DELETE FROM follows WHERE follower_profile_id = ? AND followed_profile_id = ?";

    private final JdbcTemplate jdbc;

    /**
     * 두 프로필 행을 같은 순서로 잠근다. 트랜잭션 안에서 관계를 읽기 전에 부른다. 없는 프로필은 건너뛴다.
     * 프로필의 공개 설정 변경도 이 행을 바꾸므로, 잠근 뒤 읽은 공개 설정은 트랜잭션이 끝날 때까지 바뀌지 않는다.
     */
    public void lockPair(UUID first, UUID second) {
        jdbc.query(LOCK_PAIR, (rs, row) -> rs.getObject(1, UUID.class), first, second);
    }

    /**
     * 팔로우를 성립시킨다. 이미 있으면 그대로 둔다(친한 친구 지정과 성립 시각을 바꾸지 않는다).
     *
     * @return 새로 만들었으면 true. 알림은 새로 만들었을 때만 만든다(social.md "알림 생성")
     */
    public boolean insert(UUID followerId, UUID followedId, Instant now) {
        return jdbc.update(INSERT, followerId, followedId, now.atOffset(ZoneOffset.UTC)) == 1;
    }

    /** 같은 방향의 팔로우와 친한 친구 지정(같은 행의 close_friend_at)을 지운다. 없으면 아무것도 하지 않는다. */
    public void delete(UUID followerId, UUID followedId) {
        jdbc.update(DELETE, followerId, followedId);
    }
}

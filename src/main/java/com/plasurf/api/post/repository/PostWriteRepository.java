package com.plasurf.api.post.repository;

import com.plasurf.api.post.entity.PostCreationKey;
import com.plasurf.api.post.entity.PostDraft;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 게시글 작성, 수정, 삭제의 쓰기. 근거: plasurf-docs design/data-model.md posts, post_photos, post_creation_keys */
@Repository
@RequiredArgsConstructor
public class PostWriteRepository {

    /**
     * 키를 차지한다. 만료된 키는 새 키로 보고 같은 행을 바꾼다. 만료 전이면 아무것도 바꾸지 않지만 ON CONFLICT DO UPDATE가 그 행을 잠가,
     * 이어서 읽는 결과(FIND_KEY)가 커밋까지 만료 정리로 사라지지 않는다.
     * 같은 키를 다른 트랜잭션이 먼저 넣었으면 PK에서 그 커밋을 기다린 뒤 결과를 본다(design/api/README.md "오류와 재시도").
     */
    private static final String CLAIM_KEY = "INSERT INTO post_creation_keys AS k (profile_id, key, request_digest, post_id, expires_at) "
            + "VALUES (?, ?, ?, ?, ?) ON CONFLICT (profile_id, key) DO UPDATE SET request_digest = EXCLUDED.request_digest, "
            + "post_id = EXCLUDED.post_id, expires_at = EXCLUDED.expires_at WHERE k.expires_at <= ?";
    private static final String FIND_KEY = "SELECT request_digest, post_id FROM post_creation_keys WHERE profile_id = ? AND key = ?";
    private static final String KEEP_KEY = "UPDATE post_creation_keys SET expires_at = ? WHERE profile_id = ? AND key = ?";
    private static final String INSERT = "INSERT INTO posts (id, author_profile_id, place_id, body, content_version, created_at, updated_at) "
            + "VALUES (?, ?, ?, ?, 1, ?, ?)";
    private static final String LOCK_OWN = "SELECT body FROM posts WHERE id = ? AND author_profile_id = ? FOR UPDATE";
    private static final String PHOTOS = "SELECT media_id FROM post_photos WHERE post_id = ? ORDER BY position";
    private static final String UPDATE = "UPDATE posts SET body = ?, content_version = content_version + 1, updated_at = ? WHERE id = ?";
    private static final String DELETE = "DELETE FROM posts WHERE id = ?";
    private static final String DELETE_PHOTOS = "DELETE FROM post_photos WHERE post_id = ?";
    private static final String INSERT_PHOTO = "INSERT INTO post_photos (post_id, media_id, position) VALUES (?, ?, ?)";
    private static final String DELETE_ALL_PHOTOS = "DELETE FROM post_photos WHERE post_id IN (SELECT id FROM posts WHERE author_profile_id = ?)";
    private static final String DELETE_ALL = "DELETE FROM posts WHERE author_profile_id = ?";
    private static final String DELETE_ALL_KEYS = "DELETE FROM post_creation_keys WHERE profile_id = ?";

    private final JdbcTemplate jdbc;

    /** UUIDv7을 DB에서 받는 이유: 다른 ID(follow_requests 등)와 같은 생성 방식을 쓴다(PostgreSQL 18 uuidv7). */
    public UUID newPostId() {
        return jdbc.queryForObject("SELECT uuidv7()", UUID.class);
    }

    /**
     * 차지했는지 돌려준다(상태를 바꾸면서 값을 돌려주는 이유: 확인과 쓰기가 한 문장이어야 같은 키의 두 요청이 모두 차지하지 못한다).
     *
     * @param postId 차지하면 만들 게시글
     * @param expiresAt 임시 만료 시각(NOT NULL). 작성을 마치면 keepKeyUntil로 다시 정한다
     * @param now 남아 있던 키의 만료 판정 시각. 그 키의 만료 시각과 같으면 만료다
     */
    public boolean claimKey(UUID profileId, String key, byte[] digest, UUID postId, Instant expiresAt, Instant now) {
        return jdbc.update(CLAIM_KEY, profileId, key, digest, postId, utc(expiresAt), utc(now)) == 1;
    }

    /** 전제조건: 같은 트랜잭션에서 claimKey가 true였다. */
    public void keepKeyUntil(UUID profileId, String key, Instant expiresAt) {
        jdbc.update(KEEP_KEY, utc(expiresAt), profileId, key);
    }

    /** 전제조건: 같은 트랜잭션에서 claimKey가 false였다(그 행을 잠그고 있다). */
    public PostCreationKey findKey(UUID profileId, String key) {
        return jdbc.queryForObject(FIND_KEY, (rs, row) -> new PostCreationKey(rs.getBytes("request_digest"), rs.getObject("post_id", UUID.class)),
                profileId, key);
    }

    public void insert(UUID postId, UUID authorId, UUID placeId, PostDraft draft, Instant now) {
        jdbc.update(INSERT, postId, authorId, placeId, draft.text(), utc(now), utc(now));
        insertPhotos(postId, draft.photoIds());
    }

    /** 자기 글만 잠근다. 남의 글은 잠그지 않아, 권한 없는 요청이 작성자의 수정을 기다리게 하지 못한다. */
    public Optional<PostDraft> lockOwn(UUID postId, UUID authorId) {
        // 본문이 NULL일 수 있어 본문만 꺼내 Optional로 바꾸지 않는다(사진만 있는 글이 없는 글로 보인다).
        return jdbc.query(LOCK_OWN, (rs, row) -> new PostDraft(rs.getString("body"), List.of()), postId, authorId).stream().findFirst()
                .map(post -> new PostDraft(post.text(), jdbc.queryForList(PHOTOS, UUID.class, postId)));
    }

    /** 내용을 바꾸고 버전을 한 번 올린다. 사진 순번은 1부터 연속이다. 전제조건: 내용이 실제로 바뀌었다(data-model posts). */
    public void update(UUID postId, PostDraft next, boolean photosChanged, Instant now) {
        jdbc.update(UPDATE, next.text(), utc(now), postId);
        if (photosChanged) {
            jdbc.update(DELETE_PHOTOS, postId);
            insertPhotos(postId, next.photoIds());
        }
    }

    /** 작성 키는 지우지 않는다(만료까지 남아 재시도에 IDEMPOTENCY_RESULT_GONE을 준다). */
    public void delete(UUID postId) {
        jdbc.update(DELETE_PHOTOS, postId);
        jdbc.update(DELETE, postId);
    }

    /**
     * 프로필 삭제. 게시글과 사진 연결, 작성 키를 모두 지운다(data-model post_creation_keys). 전제조건: 계정 행을 잠갔다.
     * 이미지 정리는 부르는 쪽이 소유 이미지 전체로 한다.
     */
    public void deleteAllOf(UUID authorId) {
        jdbc.update(DELETE_ALL_PHOTOS, authorId);
        jdbc.update(DELETE_ALL, authorId);
        jdbc.update(DELETE_ALL_KEYS, authorId);
    }

    private void insertPhotos(UUID postId, List<UUID> mediaIds) {
        for (int i = 0; i < mediaIds.size(); i++) {
            jdbc.update(INSERT_PHOTO, postId, mediaIds.get(i), i + 1);
        }
    }

    /** PostgreSQL 드라이버가 Instant를 받지 않아 OffsetDateTime(UTC)으로 넘긴다. */
    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}

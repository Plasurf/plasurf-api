package com.plasurf.api.record.controller;

import static com.plasurf.api.social.controller.SocialFixture.NOW;
import static com.plasurf.api.social.controller.SocialFixture.ts;

import com.plasurf.api.social.controller.SocialFixture;
import com.plasurf.api.support.PostgresTestDatabase;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 장소 상세와 내 장소 기록 테스트, 게시글과 피드 테스트(post, feed)가 같이 쓰는 데이터 준비. 회원, 관계, HTTP 호출은 SocialFixture를 쓴다.
 * 장소, 분류, 레이블, 사진, 노출 제한은 관리자 백엔드가 쓰는 테이블이라 스키마 소유 계정(owner)으로 넣는다.
 */
public final class PlaceFixture {

    private final JdbcTemplate jdbc;
    private final JdbcTemplate owner = PostgresTestDatabase.migrateJdbc();
    private UUID admin;
    private int categorySeq;

    public PlaceFixture(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // ---- 공용 장소

    public UUID category(String code, String name, String icon, int sortOrder, boolean active) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO place_categories (id, code, name, icon_code, sort_order, active, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?)", id, code, name, icon, sortOrder, active, ts(NOW), ts(NOW));
        return id;
    }

    UUID label(String code, String name, boolean active) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO place_labels (id, code, name, type, active, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                id, code, name, "atmosphere", active, ts(NOW), ts(NOW));
        return id;
    }

    /** 영업 중이고 주소, 소개, 상세 위치가 없는 장소. 대표 카테고리를 하나 새로 만들어 붙인다. */
    public UUID place(String name) {
        return place(name, "OPERATING");
    }

    public UUID place(String name, String businessStatus) {
        UUID id = UUID.randomUUID();
        boolean verified = !businessStatus.equals("OPERATING");
        owner.update("INSERT INTO places (id, name, business_status, business_status_source, business_status_verified_at, latitude, longitude, "
                        + "created_at, updated_at) VALUES (?, ?, ?, ?, ?, 37.5, 127.0, ?, ?)",
                id, name, businessStatus, verified ? "테스트" : null, verified ? ts(NOW) : null, ts(NOW), ts(NOW));
        categorySeq++;
        UUID category = category("cat_" + categorySeq + "_" + id.toString().substring(0, 4), "분류" + categorySeq, "book", 0, true);
        assignCategory(id, category, true);
        return id;
    }

    /** 좌표를 바꾼다. place()가 만드는 좌표는 모두 (37.5, 127.0)이다. */
    public UUID moveTo(UUID place, double latitude, double longitude) {
        owner.update("UPDATE places SET latitude = ?, longitude = ? WHERE id = ?", latitude, longitude, place);
        return place;
    }

    public void assignCategory(UUID place, UUID category, boolean primary) {
        owner.update("INSERT INTO place_category_assignments (place_id, category_id, is_primary) VALUES (?, ?, ?)", place, category, primary);
    }

    void assignLabel(UUID place, UUID label) {
        owner.update("INSERT INTO place_label_assignments (place_id, label_id) VALUES (?, ?)", place, label);
    }

    public void photo(UUID place, int position, String storageKey) {
        owner.update("INSERT INTO place_photos (id, place_id, position, storage_key, created_at) VALUES (?, ?, ?, ?, ?)",
                UUID.randomUUID(), place, position, storageKey, ts(NOW));
    }

    void details(UUID place, String description, String roadAddress, String lotAddress, String detailLocation, String sido, String sigungu,
            String eupmyeondong) {
        owner.update("UPDATE places SET description = ?, road_address = ?, lot_address = ?, detail_location = ?, sido = ?, sigungu = ?, "
                + "eupmyeondong = ? WHERE id = ?", description, roadAddress, lotAddress, detailLocation, sido, sigungu, eupmyeondong, place);
    }

    // ---- 내 장소 기록

    public Record record(UUID profile, UUID place) {
        return new Record(profile, place);
    }

    /** profile_places 한 행. 기본값: 미저장, 메모 없음, 방문 상태 NONE, 전체 공개, 리뷰 없음, 생성과 수정 사흘 전 */
    public final class Record {

        private final UUID profile;
        private final UUID place;
        private Instant savedAt;
        private String icon;
        private String memo;
        private String status = "NONE";
        private String visibility = "PUBLIC";
        private UUID reviewId;
        private long reviewVersion = 1;
        private BigDecimal rating;
        private String text;
        private List<UUID> photos = List.of();

        private Record(UUID profile, UUID place) {
            this.profile = profile;
            this.place = place;
        }

        public Record saved(Instant at, String iconCode) {
            savedAt = at;
            icon = iconCode;
            return this;
        }

        public Record memo(String value) {
            memo = value;
            return this;
        }

        Record status(String value) {
            status = value;
            return this;
        }

        public Record visibility(String value) {
            visibility = value;
            return this;
        }

        /** 최초 작성 이틀 전, 마지막 변경 하루 전 */
        public Record review(UUID id, long version, BigDecimal ratingValue, String body, List<UUID> photoIds) {
            reviewId = id;
            reviewVersion = version;
            rating = ratingValue;
            text = body;
            photos = photoIds;
            return this;
        }

        /** @return profile_places.id */
        public UUID insert() {
            UUID id = UUID.randomUUID();
            boolean reviewed = reviewId != null;
            jdbc.update("INSERT INTO profile_places (id, profile_id, place_id, saved_at, saved_icon_code, memo, status, visibility, review_id, "
                            + "review_version, rating, review, review_created_at, review_updated_at, created_at, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    id, profile, place, savedAt == null ? null : ts(savedAt), icon, memo, status, visibility, reviewId,
                    reviewed ? reviewVersion : null, rating, text, reviewed ? ts(REVIEW_CREATED) : null, reviewed ? ts(REVIEW_UPDATED) : null,
                    ts(RECORD_CREATED), ts(RECORD_CREATED));
            for (int i = 0; i < photos.size(); i++) {
                jdbc.update("INSERT INTO profile_place_photos (profile_place_id, media_id, position) VALUES (?, ?, ?)", id, photos.get(i), i + 1);
            }
            return id;
        }
    }

    static final Instant RECORD_CREATED = NOW.minus(Duration.ofDays(3));
    static final Instant REVIEW_CREATED = NOW.minus(Duration.ofDays(2));
    static final Instant REVIEW_UPDATED = NOW.minus(Duration.ofDays(1));

    /** profile_places 한 행 전체(없으면 null) */
    Map<String, Object> recordRow(UUID profile, UUID place) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM profile_places WHERE profile_id = ? AND place_id = ?", profile, place);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** 표시 순서대로 */
    List<UUID> reviewPhotos(UUID profile, UUID place) {
        return jdbc.queryForList("SELECT ph.media_id FROM profile_place_photos ph JOIN profile_places pp ON pp.id = ph.profile_place_id "
                + "WHERE pp.profile_id = ? AND pp.place_id = ? ORDER BY ph.position", UUID.class, profile, place);
    }

    long recordCount() {
        return jdbc.queryForObject("SELECT count(*) FROM profile_places", Long.class);
    }

    // ---- 이미지와 노출 제한

    /** READY이고 아직 연결하지 않은(미첨부 기한이 내일인) 이미지 */
    public UUID media(UUID ownerProfile) {
        return media(ownerProfile, "READY", NOW.plus(Duration.ofDays(1)));
    }

    /** @param unattachedExpiresAt 미첨부 정리 기준 시각. 이미 연결된 적이 있으면 null */
    public UUID media(UUID ownerProfile, String status, Instant unattachedExpiresAt) {
        UUID id = UUID.randomUUID();
        owner.update("INSERT INTO media (id, owner_profile_id, storage_key, content_type, size_bytes, status, error_code, upload_expires_at, "
                        + "unattached_expires_at, created_at, updated_at) VALUES (?, ?, ?, 'image/webp', 1024, ?, ?, ?, ?, ?, ?)",
                id, ownerProfile, "media/" + id, status, status.equals("FAILED") ? "PROCESSING_FAILED" : null, ts(NOW),
                unattachedExpiresAt == null ? null : ts(unattachedExpiresAt), ts(NOW), ts(NOW));
        return id;
    }

    public Map<String, Object> mediaRow(UUID id) {
        return jdbc.queryForMap("SELECT * FROM media WHERE id = ?", id);
    }

    /** 파일 삭제 작업(owner_profile_id, bucket_code, object_key, status)을 객체 키 순서로 */
    public List<Map<String, Object>> deletionJobs() {
        return jdbc.queryForList("SELECT owner_profile_id, bucket_code, object_key, status, attempt_count, account_purge_job_id, created_at "
                + "FROM media_deletion_jobs ORDER BY object_key");
    }

    /** 이미지를 프로필 사진으로 건다. */
    public void profilePhoto(UUID profile, UUID media) {
        owner.update("UPDATE profiles SET photo_media_id = ? WHERE id = ?", media, profile);
    }

    /** 이미지를 게시글 사진으로 건다(게시글을 하나 만든다). */
    public void postPhoto(UUID author, UUID place, UUID media) {
        UUID post = UUID.randomUUID();
        owner.update("INSERT INTO posts (id, author_profile_id, place_id, body, created_at, updated_at) VALUES (?, ?, ?, '게시글', ?, ?)",
                post, author, place, ts(NOW), ts(NOW));
        owner.update("INSERT INTO post_photos (post_id, media_id, position) VALUES (?, ?, 1)", post, media);
    }

    /** 게시글 하나. 수정 시각은 작성 시각과 같고 버전은 1이다. */
    public UUID post(UUID id, UUID author, UUID place, Instant createdAt) {
        jdbc.update("INSERT INTO posts (id, author_profile_id, place_id, body, created_at, updated_at) VALUES (?, ?, ?, '게시글', ?, ?)",
                id, author, place, ts(createdAt), ts(createdAt));
        return id;
    }

    /** 대표 리뷰에 진행 중인 노출 제한을 건다. */
    public void restrictReview(UUID reviewId, UUID author) {
        restrict("REPRESENTATIVE_REVIEW", reviewId, author, null);
    }

    /** @param endedAt 끝난 제한이면 종료 시각, 진행 중이면 null */
    public void restrictPost(UUID postId, UUID author, Instant endedAt) {
        restrict("POST", postId, author, endedAt);
    }

    private void restrict(String targetType, UUID targetId, UUID author, Instant endedAt) {
        if (admin == null) {
            admin = UUID.randomUUID();
            owner.update("INSERT INTO admin_accounts (id, email, password_hash, status, created_at, updated_at, activated_at) "
                    + "VALUES (?, ?, 'x', 'ACTIVE', ?, ?, ?)", admin, admin + "@admin.example.com", ts(NOW), ts(NOW), ts(NOW));
        }
        owner.update("INSERT INTO moderation_actions (id, target_type, target_id, subject_profile_id, action_type, reason_text, actor_admin_id, "
                        + "created_at, ended_at, retain_until) VALUES (?, ?, ?, ?, 'RESTRICT_VISIBILITY', '테스트', ?, ?, ?, ?)",
                UUID.randomUUID(), targetType, targetId, author, admin, ts(NOW.minus(Duration.ofDays(2))),
                endedAt == null ? null : ts(endedAt), endedAt == null ? null : ts(endedAt.plus(Duration.ofDays(90))));
    }

    /** 기록과 장소를 지운 뒤 SocialFixture.clear(관계, 제한, 이미지, 프로필, 계정)를 부른다. */
    public void clear(SocialFixture social) {
        jdbc.update("DELETE FROM profile_place_photos");
        jdbc.update("DELETE FROM profile_places");
        owner.update("DELETE FROM post_photos");
        owner.update("DELETE FROM posts");
        owner.update("DELETE FROM post_creation_keys");
        owner.update("UPDATE profiles SET photo_media_id = NULL WHERE photo_media_id IS NOT NULL");
        owner.update("DELETE FROM media_deletion_jobs");
        owner.update("DELETE FROM place_photos");
        owner.update("DELETE FROM place_label_assignments");
        owner.update("DELETE FROM place_labels");
        owner.update("DELETE FROM place_category_assignments");
        owner.update("DELETE FROM place_categories");
        owner.update("DELETE FROM places");
        social.clear();
        admin = null;
    }
}

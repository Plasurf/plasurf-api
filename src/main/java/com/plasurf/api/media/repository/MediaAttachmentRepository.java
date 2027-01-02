package com.plasurf.api.media.repository;

import com.plasurf.api.media.entity.AttachCandidate;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 프로필 이미지의 연결 추가와 제거. 근거: plasurf-docs design/data-model.md media("연결 추가·제거와 미사용 파일 정리는 같은 미디어 행을
 * 잠근 뒤 상태와 참조를 다시 확인한다", "최초 연결이 성공하면 unattached_expires_at을 비운다", 마지막 연결 제거), media_deletion_jobs,
 * design/data-lifecycle.md "연결과 파일 삭제"
 */
@Repository
@RequiredArgsConstructor
public class MediaAttachmentRepository {

    /**
     * ID 순서로 잠근다(data-model media: 관련 미디어 행은 ID 오름차순). 여러 장을 잠그는 요청끼리 교착되지 않게 한다.
     * NO KEY UPDATE인 이유: 키가 아닌 열만 바꾸므로, 다른 기록이 같은 이미지에 FK로 거는 KEY SHARE 잠금과 부딪히지 않는다.
     * 미사용 정리나 다른 연결 변경의 잠금과는 부딪혀 상태와 참조를 잠금 아래에서 다시 확인하게 된다.
     */
    private static final String LOCK = "SELECT id, owner_profile_id, status, unattached_expires_at FROM media WHERE id IN (:ids) "
            + "ORDER BY id FOR NO KEY UPDATE";
    private static final String MARK_ATTACHED = "UPDATE media SET unattached_expires_at = NULL WHERE id IN (:ids) AND unattached_expires_at IS NOT NULL";
    /** 마지막 연결 확인: 프로필 사진, 리뷰 사진, 게시글 사진(data-model media "마지막 연결을 제거할 때") */
    private static final String REFERENCED = "SELECT EXISTS (SELECT 1 FROM profiles WHERE photo_media_id = :id) "
            + "OR EXISTS (SELECT 1 FROM profile_place_photos WHERE media_id = :id) OR EXISTS (SELECT 1 FROM post_photos WHERE media_id = :id)";
    private static final String MARK_DELETING = "UPDATE media SET status = 'DELETING', updated_at = :now WHERE id = :id AND status = 'READY' "
            + "RETURNING owner_profile_id, storage_key";
    /** 회원 파일은 소유 프로필을 기록한다. 계정 파기 작업과는 무관하게 등록한다(data-model media_deletion_jobs). */
    private static final String QUEUE_DELETION = "INSERT INTO media_deletion_jobs (id, owner_profile_id, bucket_code, object_key, status, "
            + "attempt_count, created_at, updated_at) VALUES (uuidv7(), :owner, 'media', :key, 'QUEUED', 0, :now, :now)";
    private static final String LOCK_READY_OF = "SELECT id FROM media WHERE owner_profile_id = :owner AND status = 'READY' ORDER BY id FOR NO KEY UPDATE";
    /** MARK_DELETING과 QUEUE_DELETION을 한 문장으로 한다. 프로필 하나의 이미지 전체라 한 장씩 하면 왕복이 장수의 두 배가 된다. */
    private static final String DELETE_ALL_READY_OF = "WITH deleting AS (UPDATE media SET status = 'DELETING', updated_at = :now "
            + "WHERE owner_profile_id = :owner AND status = 'READY' RETURNING owner_profile_id, storage_key) "
            + "INSERT INTO media_deletion_jobs (id, owner_profile_id, bucket_code, object_key, status, attempt_count, created_at, updated_at) "
            + "SELECT uuidv7(), owner_profile_id, 'media', storage_key, 'QUEUED', 0, :now, :now FROM deleting";

    private final NamedParameterJdbcTemplate jdbc;

    /** @return 찾은 행만. 없는 ID는 빠진다 */
    public Map<UUID, AttachCandidate> lock(Collection<UUID> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        return jdbc.query(LOCK, Map.of("ids", ids), (rs, row) -> {
            OffsetDateTime expires = rs.getObject("unattached_expires_at", OffsetDateTime.class);
            return new AttachCandidate(rs.getObject("id", UUID.class), rs.getObject("owner_profile_id", UUID.class), rs.getString("status"),
                    expires == null ? null : expires.toInstant());
        }).stream().collect(Collectors.toMap(AttachCandidate::id, Function.identity()));
    }

    /** 미첨부 정리 대상에서 뺀다. updated_at(상태 변경 시각)은 상태가 그대로라 두지 않는다. */
    public void markAttached(Collection<UUID> ids) {
        if (!ids.isEmpty()) {
            jdbc.update(MARK_ATTACHED, Map.of("ids", ids));
        }
    }

    /** 전제조건: lock으로 잠근 행이고, 이 트랜잭션의 연결 변경을 이미 반영했다. */
    public boolean referenced(UUID mediaId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(REFERENCED, Map.of("id", mediaId), Boolean.class));
    }

    /** 프로필의 READY 이미지를 미첨부까지 모두 잠근다(ID 오름차순). */
    public void lockReadyOf(UUID ownerProfileId) {
        jdbc.queryForList(LOCK_READY_OF, Map.of("owner", ownerProfileId), UUID.class);
    }

    /**
     * 프로필 삭제. READY 이미지를 모두 DELETING으로 바꾸고 파일 삭제 작업을 등록한다. 변환이 끝나지 않은 이미지는 업로드 정리 기한에 따라 지운다.
     * 잠근 뒤 READY가 된 이미지가 있으면 함께 바꾼다. 주의: 변환 worker가 이미지 행을 여러 개 함께 잠그게 되면 잠금 순서를 다시 확인한다.
     * 전제조건: lockReadyOf로 잠갔고, 프로필 사진과 기록, 게시글의 연결을 모두 지웠다. 근거: design/data-lifecycle.md "프로필 삭제"
     */
    public void markAllDeletingOf(UUID ownerProfileId, Instant now) {
        jdbc.update(DELETE_ALL_READY_OF, Map.of("owner", ownerProfileId, "now", now.atOffset(ZoneOffset.UTC)));
    }

    /**
     * DELETING 전환과 표시용 파일 삭제 작업 등록을 함께 한다. READY가 아니면 아무것도 하지 않는다(연결돼 있던 이미지는 READY다).
     * 원본 키는 등록하지 않는다: 원본은 변환 완료 작업이 따로 기록하고 비운다(data-model media "변환 완료 시").
     */
    public void markDeleting(UUID mediaId, Instant now) {
        OffsetDateTime at = now.atOffset(ZoneOffset.UTC);
        jdbc.query(MARK_DELETING, Map.of("id", mediaId, "now", at), (rs, row) -> Map.of("owner", rs.getObject("owner_profile_id", UUID.class),
                "key", rs.getString("storage_key"))).forEach(job -> jdbc.update(QUEUE_DELETION, Map.of("owner", job.get("owner"),
                "key", job.get("key"), "now", at)));
    }
}

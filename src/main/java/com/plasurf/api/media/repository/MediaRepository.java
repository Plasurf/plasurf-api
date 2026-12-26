package com.plasurf.api.media.repository;

import com.plasurf.api.media.entity.AttachCandidate;
import com.plasurf.api.media.entity.MemberImage;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 업로드 행 만들기와 소유 프로필의 조회. 근거: plasurf-docs design/data-model.md media */
@Repository
@RequiredArgsConstructor
public class MediaRepository {

    private static final String INSERT = "INSERT INTO media (id, owner_profile_id, storage_key, source_storage_key, content_type, "
            + "size_bytes, status, upload_expires_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'PENDING', ?, ?, ?)";
    /** 소유자 조건을 조회에 둔다. 없는 ID와 남의 이미지가 같은 404가 된다. */
    private static final String FIND_OWNED = "SELECT id, owner_profile_id, status, unattached_expires_at, storage_key, width, height, "
            + "error_code FROM media WHERE id = ? AND owner_profile_id = ?";

    private final JdbcTemplate jdbc;

    /** 객체 키에 ID가 들어가 INSERT 전에 받는다. 다른 ID처럼 DB의 UUIDv7을 쓴다. */
    public UUID newId() {
        return jdbc.queryForObject("SELECT uuidv7()", UUID.class);
    }

    public void insert(UUID id, UUID ownerProfileId, String storageKey, String sourceStorageKey, String contentType, long sizeBytes,
            Instant uploadExpiresAt, Instant now) {
        OffsetDateTime at = now.atOffset(ZoneOffset.UTC);
        jdbc.update(INSERT, id, ownerProfileId, storageKey, sourceStorageKey, contentType, sizeBytes,
                uploadExpiresAt.atOffset(ZoneOffset.UTC), at, at);
    }

    public Optional<MemberImage> findOwned(UUID id, UUID ownerProfileId) {
        return jdbc.query(FIND_OWNED, (rs, row) -> {
            OffsetDateTime expires = rs.getObject("unattached_expires_at", OffsetDateTime.class);
            AttachCandidate candidate = new AttachCandidate(rs.getObject("id", UUID.class), rs.getObject("owner_profile_id", UUID.class),
                    rs.getString("status"), expires == null ? null : expires.toInstant());
            return new MemberImage(candidate, rs.getString("storage_key"), rs.getObject("width", Integer.class),
                    rs.getObject("height", Integer.class), rs.getString("error_code"));
        }, id, ownerProfileId).stream().findFirst();
    }
}

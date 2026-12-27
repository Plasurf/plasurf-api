package com.plasurf.api.report.repository;

import com.plasurf.api.profile.repository.ProfileViewQuery;
import com.plasurf.api.report.entity.ReportTargetType;
import com.plasurf.api.report.entity.ReportedContent;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
class ReportedProfileReader implements ReportTargetReader {

    private static final String LOCK = "SELECT content_version, username, nickname, bio, photo_media_id FROM profiles WHERE id = ? FOR SHARE";
    private static final String PHOTO_KEY = "SELECT storage_key FROM media WHERE id = ?";

    private final ProfileViewQuery profileViewQuery;
    private final JdbcTemplate jdbc;

    @Override
    public ReportTargetType type() {
        return ReportTargetType.PROFILE;
    }

    /**
     * 다른 프로필 조회와 같다: 본인이거나, 숨김(삭제, 계정 비활성, 노출 제한)이 아니다. 목록을 볼 수 있는지는 보지 않는다.
     * 차단 관계의 프로필도 신고할 수 있다. 조회가 기본 정보와 신고용 version을 준다(plasurf-docs design/api/profiles.md "다른 프로필 조회").
     */
    @Override
    public boolean isVisible(UUID viewerId, UUID targetId) {
        return profileViewQuery.findListAccess(viewerId, targetId).isPresent();
    }

    @Override
    public Optional<UUID> findOwnerProfile(UUID targetId) {
        return Optional.of(targetId);
    }

    @Override
    public Optional<ReportedContent> lock(UUID targetId) {
        return jdbc.query(LOCK, (rs, row) -> {
            Map<String, Object> content = new LinkedHashMap<>();
            content.put("username", rs.getString("username"));
            content.put("nickname", rs.getString("nickname"));
            content.put("bio", rs.getString("bio"));
            return new ReportedContent(rs.getLong("content_version"), content, photoKeys(rs.getObject("photo_media_id", UUID.class)));
        }, targetId).stream().findFirst();
    }

    /** 사진 ID는 잠근 행에서 읽었고 이미지의 키는 바뀌지 않아, 잠금을 기다렸어도 본문과 어긋나지 않는다. */
    private List<String> photoKeys(UUID mediaId) {
        return mediaId == null ? List.of() : jdbc.queryForList(PHOTO_KEY, String.class, mediaId);
    }
}

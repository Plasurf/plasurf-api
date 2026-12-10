package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.dto.MyProfilesResponse.Item;
import com.plasurf.api.auth.dto.MyProfilesResponse.Photo;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 내 계정의 프로필 목록. 근거: plasurf-docs design/api/authentication.md "내 계정의 프로필 목록 조회"(plasurf-docs PR #9)
 * SQL로 읽는 이유: 응답에 필요한 열만 한 번에 읽는다(MyAccountQuery와 같다).
 * 순서: 기본 프로필 먼저, 나머지는 만든 순서. 같은 시각이면 id로 고정해 응답이 흔들리지 않게 한다.
 * 사진 미디어의 상태는 보지 않는다: 문서상 ready가 된 미디어만 프로필에 연결되고, 미디어 업로드 기능은 아직 없다.
 */
@Repository
@RequiredArgsConstructor
public class MyProfilesQuery {

    private static final String SQL = "SELECT id, username, nickname, photo_media_id, is_default FROM profiles "
            + "WHERE account_id = ? AND status = 'ACTIVE' ORDER BY is_default DESC, created_at, id";

    private final JdbcTemplate jdbc;

    public List<Item> findActive(UUID accountId) {
        return jdbc.query(SQL, (rs, row) -> {
            UUID id = rs.getObject("id", UUID.class);
            UUID mediaId = rs.getObject("photo_media_id", UUID.class);
            return new Item(id, rs.getString("username"), rs.getString("nickname"),
                    mediaId == null ? null : Photo.ofProfile(id, mediaId), rs.getBoolean("is_default"));
        }, accountId);
    }
}

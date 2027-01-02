package com.plasurf.api.profile.entity;

import java.util.UUID;

/**
 * 콘텐츠 작성 프로필의 표시 정보. 열람 가능 여부는 이 값을 읽은 쿼리가 이미 판정했다.
 *
 * @param nickname 없으면 null
 * @param photoMediaId profiles.photo_media_id. 없으면 null
 */
public record Author(UUID id, String username, String nickname, UUID photoMediaId) {
}

package com.plasurf.api.profile.entity;

import com.plasurf.api.common.json.FieldChange;
import java.util.UUID;

/**
 * 형식과 값 범위 검사를 마친 내 프로필 수정 요청(ProfileWriteRequest.parseUpdate가 만든다). 보내지 않은 필드는 null이고 유지한다.
 * 근거: plasurf-docs design/api/profiles.md "내 프로필 수정"
 *
 * @param username 정규화했고 형식과 예약어 검사를 통과한 값. null로 지울 수 없어 FieldChange로 감싸지 않는다
 * @param nickname 공통 입력 처리를 마친 값. 비었거나 null을 보냈으면 value가 null(지운다)
 * @param bio nickname과 같다
 * @param photoId null을 보냈으면 value가 null(사진을 뗀다)
 * @param visibility null로 지울 수 없어 FieldChange로 감싸지 않는다
 */
public record ProfilePatch(Username username, FieldChange<String> nickname, FieldChange<String> bio, FieldChange<UUID> photoId,
        ProfileVisibility visibility) {
}

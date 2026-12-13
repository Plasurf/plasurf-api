package com.plasurf.api.profile.entity;

/**
 * 형식과 값 범위 검사를 마친 새 프로필 요청(ProfileWriteRequest.parseCreate가 만든다).
 * 근거: plasurf-docs design/api/profiles.md "새 프로필 생성"
 *
 * @param username 정규화했고 형식과 예약어 검사를 통과한 값
 * @param nickname 공통 입력 처리를 마친 값. 없으면 null
 * @param bio nickname과 같다
 */
public record NewProfile(Username username, String nickname, String bio) {
}

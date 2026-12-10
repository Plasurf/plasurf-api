package com.plasurf.api.auth.dto;

import java.util.UUID;

/** 가입 완료로 만든 계정과 첫 기본 프로필, 그 프로필로 연 회원 세션의 토큰 */
public record CreatedAccount(UUID accountId, UUID profileId, IssuedLogin login) {
}

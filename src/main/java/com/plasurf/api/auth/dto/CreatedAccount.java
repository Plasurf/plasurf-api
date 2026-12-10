package com.plasurf.api.auth.dto;

import java.util.UUID;

/** 가입 완료로 만든 계정과 첫 기본 프로필. 로그인 세션과 Access JWT 발급(다음 작업)이 쓴다. */
public record CreatedAccount(UUID accountId, UUID profileId) {
}

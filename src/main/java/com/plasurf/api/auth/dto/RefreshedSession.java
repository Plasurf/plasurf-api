package com.plasurf.api.auth.dto;

import java.util.UUID;

/** 갱신으로 발급한 Access JWT와 새 갱신 토큰, 그 토큰의 프로필. 토큰 원문은 IssuedLogin.toString이 가린다. */
public record RefreshedSession(UUID profileId, IssuedLogin login) {
}

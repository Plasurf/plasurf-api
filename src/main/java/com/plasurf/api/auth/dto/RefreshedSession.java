package com.plasurf.api.auth.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * 갱신으로 발급한 Access JWT와 새 갱신 토큰, 그 토큰의 프로필. 토큰 원문은 IssuedLogin.toString이 가린다.
 *
 * @param issuedAt 서비스가 잠금을 얻은 뒤 읽어 발급에 쓴 시각. 쿠키 Max-Age를 같은 시각 기준으로 계산하려고 담는다
 */
public record RefreshedSession(UUID profileId, Instant issuedAt, IssuedLogin login) {
}

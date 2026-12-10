package com.plasurf.api.common.web;

import java.util.UUID;

/**
 * 확인을 마친 회원 요청의 주체. 회원 권한이 필요한 컨트롤러 메서드는 이 타입을 인자로 받는다(MemberPrincipalResolver).
 *
 * @param profileId 현재 토큰의 행위자 프로필. 이 계정의 활성 프로필임을 확인했다
 * @param authVersion 토큰의 auth_version. 확인 시점의 계정 값과 같았다. 새 토큰을 발급하는 쪽은 이 값을 계정의 현재 값과 다시 비교한다(PR #42 리뷰)
 */
public record MemberPrincipal(UUID accountId, UUID sessionId, UUID profileId, long authVersion) {
}

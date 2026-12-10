package com.plasurf.api.auth.dto;

import java.util.List;
import java.util.UUID;

/**
 * 근거: plasurf-docs design/api/openapi/member/authentication.yaml MemberAccount, design/api/authentication.md "내 계정 조회"
 * 외부 사용자 식별자(provider_subject)와 비밀번호 해시는 담지 않는다(문서).
 *
 * @param defaultProfileId 계정의 활성 기본 프로필
 * @param profileId 현재 토큰의 프로필
 * @param linkedProviders 연결된 OAuth 공급자 코드. 없으면 빈 목록
 */
public record MyAccountResponse(UUID id, String email, UUID defaultProfileId, UUID profileId, List<String> linkedProviders,
        boolean hasPassword) {

    /** 기본 toString은 이메일을 찍는다 (docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "MyAccountResponse[id=" + id + ", email=<hidden>, defaultProfileId=" + defaultProfileId + ", profileId=" + profileId
                + ", linkedProviders=" + linkedProviders + ", hasPassword=" + hasPassword + "]";
    }
}

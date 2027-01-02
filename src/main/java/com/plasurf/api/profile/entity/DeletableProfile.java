package com.plasurf.api.profile.entity;

import java.util.UUID;

/**
 * 지울 수 있다고 확인하고 잠근 프로필. 근거: plasurf-docs design/api/profiles.md "프로필 삭제"
 *
 * @param username 예약할 이름
 * @param newDefaultId 기본 프로필을 지울 때 새 기본이 될 활성 프로필. 기본이 아닌 프로필을 지우면 null
 */
public record DeletableProfile(UUID accountId, UUID id, String username, UUID newDefaultId) {

    /** 기본 문자열에는 사용자명이 들어간다(docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "DeletableProfile[id=" + id + "]";
    }
}

package com.plasurf.api.profile.dto;

/**
 * 근거: plasurf-docs design/api/openapi/member/profiles.yaml checkUsername 200 (normalizedUsername, available)
 * 정규화한 이름을 돌려주는 확인 응답이라 사용자명이 들어 있다. 로그에 통째로 찍지 않는다(docs/code-guide.md "9. 로그").
 */
public record UsernameAvailabilityResponse(String normalizedUsername, boolean available) {

    @Override
    public String toString() {
        return "UsernameAvailabilityResponse[normalizedUsername=<hidden>, available=" + available + "]";
    }
}

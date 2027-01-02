package com.plasurf.api.profile.dto;

import java.util.UUID;

/**
 * 근거: plasurf-docs design/api/openapi/member/profiles.yaml getMyProfile, MyProfile(ProfileView + isDefault, restricted),
 *       design/api/profiles.md "프로필 응답 형식"의 MyProfile 행
 *
 * @param nickname 없으면 null
 * @param photo 사진이 없으면 null
 * @param bio 없으면 null
 * @param visibility public 또는 private
 * @param version 프로필 내용 버전(profiles.content_version)
 * @param restricted 이 프로필에 종료되지 않은 노출 제한이 있는지
 */
public record MyProfileResponse(UUID id, String username, String nickname, ProfilePhoto photo, String bio, String visibility,
        boolean canViewSavedPlaces, boolean canViewConnections, long followerCount, long followingCount, String version,
        boolean isDefault, boolean restricted) {
}

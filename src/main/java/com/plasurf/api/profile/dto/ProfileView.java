package com.plasurf.api.profile.dto;

import java.util.UUID;

/**
 * 다른 회원이 보는 프로필. 근거: plasurf-docs design/api/openapi/member/profiles.yaml ProfileView, design/api/profiles.md "프로필 응답 형식"
 *
 * @param nickname 없으면 null
 * @param photo 사진이 없으면 null
 * @param bio 없으면 null
 * @param visibility public 또는 private. 차단 관계로 기본 정보만 줄 때 null
 * @param canViewSavedPlaces 저장 장소 목록을 열 수 있는지
 * @param canViewConnections 팔로워·팔로잉 목록을 열 수 있는지
 * @param followerCount 관계 목록을 볼 수 없으면 null
 * @param followingCount 관계 목록을 볼 수 없으면 null
 * @param version 신고 가능한 상세에서만 제공하는 프로필 내용 버전. 그 밖에서는 null
 */
public record ProfileView(UUID id, String username, String nickname, ProfilePhoto photo, String bio, String visibility,
        boolean canViewSavedPlaces, boolean canViewConnections, Long followerCount, Long followingCount, String version) {

    /** 자기 자신을 다른 프로필 조회로 열었을 때: 내 프로필과 같은 값에서 isDefault, restricted만 뺀다(profiles.md "다른 프로필 조회"). */
    public static ProfileView of(MyProfileResponse mine) {
        return new ProfileView(mine.id(), mine.username(), mine.nickname(), mine.photo(), mine.bio(), mine.visibility(),
                mine.canViewSavedPlaces(), mine.canViewConnections(), mine.followerCount(), mine.followingCount(), mine.version());
    }
}

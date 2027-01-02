package com.plasurf.api.social.dto;

import com.plasurf.api.profile.dto.ProfileRef;
import com.plasurf.api.social.entity.FollowRequestEntry;
import com.plasurf.api.social.entity.FollowRequestStatus;
import java.time.Instant;
import java.util.UUID;

/** 근거: plasurf-docs design/api/openapi/member/social.yaml FollowRequest, components.yaml ProfileRef */
public record FollowRequestResponse(UUID id, ProfileRef from, ProfileRef to, FollowRequestStatus status, Instant createdAt) {

    public static FollowRequestResponse from(FollowRequestEntry entry) {
        return new FollowRequestResponse(entry.id(), ref(entry.from()), ref(entry.to()), entry.status(), entry.createdAt());
    }

    private static ProfileRef ref(FollowRequestEntry.Party party) {
        return ProfileRef.of(party.id(), party.username(), party.nickname(), party.photoMediaId());
    }
}

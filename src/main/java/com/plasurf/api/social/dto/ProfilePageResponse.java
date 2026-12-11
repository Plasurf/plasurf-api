package com.plasurf.api.social.dto;

import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.profile.dto.ProfileRef;
import com.plasurf.api.social.entity.ListedProfile;
import java.util.List;

/**
 * 근거: plasurf-docs design/api/openapi/member/components.yaml ProfilePage({ items: ProfileRef[], nextCursor }),
 *       design/api/profiles.md "프로필 응답 형식"
 *
 * @param nextCursor 다음 페이지가 없으면 null
 */
public record ProfilePageResponse(List<ProfileRef> items, String nextCursor) {

    public static ProfilePageResponse of(CursorPage<ListedProfile> page) {
        CursorPage<ProfileRef> items = page.map(p -> ProfileRef.of(p.id(), p.username(), p.nickname(), p.photoMediaId()));
        return new ProfilePageResponse(items.items(), items.nextCursor());
    }
}

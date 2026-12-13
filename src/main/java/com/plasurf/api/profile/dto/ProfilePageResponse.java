package com.plasurf.api.profile.dto;

import com.plasurf.api.common.page.CursorPage;
import java.util.List;

/**
 * 근거: plasurf-docs design/api/openapi/member/components.yaml ProfilePage({ items: ProfileRef[], nextCursor }),
 *       design/api/profiles.md "프로필 응답 형식"
 *
 * @param nextCursor 다음 페이지가 없으면 null
 */
public record ProfilePageResponse(List<ProfileRef> items, String nextCursor) {

    public static ProfilePageResponse of(CursorPage<ProfileRef> page) {
        return new ProfilePageResponse(page.items(), page.nextCursor());
    }
}

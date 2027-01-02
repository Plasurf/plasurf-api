package com.plasurf.api.social.dto;

import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.social.entity.FollowRequestEntry;
import java.util.List;

/**
 * 근거: plasurf-docs design/api/openapi/member/social.yaml listFollowRequests, FollowRequestPage
 *
 * @param nextCursor 다음 페이지가 없으면 null
 */
public record FollowRequestPageResponse(List<FollowRequestResponse> items, String nextCursor) {

    public static FollowRequestPageResponse of(CursorPage<FollowRequestEntry> page) {
        CursorPage<FollowRequestResponse> items = page.map(FollowRequestResponse::from);
        return new FollowRequestPageResponse(items.items(), items.nextCursor());
    }
}

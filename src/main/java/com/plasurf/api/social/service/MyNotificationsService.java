package com.plasurf.api.social.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.social.dto.NotificationPageResponse;
import com.plasurf.api.social.entity.ReceivedNotification;
import com.plasurf.api.social.entity.ReceivedNotification.SortKey;
import com.plasurf.api.social.repository.MyNotificationsQuery;
import com.plasurf.api.social.repository.NotificationRepository;
import java.time.Clock;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/social.md "알림 목록 조회", "알림 읽음 처리", design/api/README.md "페이지 조회" */
@Service
@RequiredArgsConstructor
public class MyNotificationsService {

    /** 커서의 경로 구분값. 조회 조건이 없어 경로와 접근 주체(수신 프로필)만 대조한다. */
    static final String ROUTE = "GET /me/notifications";

    private final MyNotificationsQuery myNotificationsQuery;
    private final NotificationRepository notificationRepository;
    private final CursorCodec cursorCodec;
    private final Clock clock;

    /**
     * 계정과 토큰 프로필 확인은 MemberPrincipalResolver가 마쳤다. 읽기만 하고 read_at을 바꾸지 않는다(문서).
     *
     * @param recipientProfileId 현재 토큰의 프로필
     * @param cursor 쿼리의 cursor 원문. 없으면 null
     * @throws com.plasurf.api.common.error.ApiException 400 INVALID_CURSOR
     */
    @Transactional(readOnly = true)
    public NotificationPageResponse list(UUID recipientProfileId, String cursor, PageLimit limit) {
        CursorScope scope = CursorScope.of(ROUTE, recipientProfileId);
        SortKey after = cursorCodec.decode(cursor, scope, SortKey.class).orElse(null);
        CursorPage<ReceivedNotification> page = CursorPage.of(
                myNotificationsQuery.findPage(recipientProfileId, after, limit.fetchSize()), limit,
                last -> cursorCodec.encode(scope, last.sortKey()));
        return NotificationPageResponse.of(page, myNotificationsQuery.countUnread(recipientProfileId));
    }

    /**
     * 최초 읽음 시각만 기록하고, 목록 항목과 같은 모양과 조건(actor, followRequestId)으로 돌려준다.
     *
     * @throws ApiException 404 NOT_FOUND: 없거나 남이 받은 알림
     */
    @Transactional
    public NotificationPageResponse.Item markRead(UUID recipientProfileId, UUID notificationId) {
        if (!notificationRepository.markRead(notificationId, recipientProfileId, clock.instant())) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
        return NotificationPageResponse.Item.from(myNotificationsQuery.findOne(recipientProfileId, notificationId).orElseThrow());
    }
}

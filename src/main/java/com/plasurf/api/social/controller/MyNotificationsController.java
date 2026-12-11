package com.plasurf.api.social.controller;

import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.social.dto.NotificationPageResponse;
import com.plasurf.api.social.service.MyNotificationsService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 근거: plasurf-docs design/api/openapi/member/social.yaml listNotifications, markNotificationRead,
 *       design/api/social.md "알림 목록 조회", "알림 읽음 처리"
 */
@RestController
@RequiredArgsConstructor
public class MyNotificationsController {

    private final MyNotificationsService myNotificationsService;

    /**
     * 회원 권한: MemberPrincipal 인자(MemberPrincipalResolver)가 토큰, 계정, 토큰 프로필을 확인한다(401, 토큰 프로필이 삭제됐으면 409).
     * 인자 순서상 인증 확인이 먼저라 토큰이 없으면 limit, cursor가 잘못돼도 401이다.
     * limit는 문자열로 받아 PageLimit이 정수와 범위를 함께 확인한다(400 VALIDATION_FAILED).
     * 수신자에 따라 달라지는 인증 응답이라 캐시 금지(social.yaml listNotifications Cache-Control PrivateNoStore).
     */
    @GetMapping(ApiPaths.V1 + "/me/notifications")
    public ResponseEntity<NotificationPageResponse> list(MemberPrincipal member,
            @RequestParam(required = false) String cursor, @RequestParam(required = false) String limit) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(myNotificationsService.list(member.profileId(), cursor, PageLimit.parse(limit)));
    }

    /**
     * 회원 권한은 목록과 같다. 인자 순서상 인증 확인(401)이 경로 ID 형식 확인(400 VALIDATION_FAILED)보다 먼저다.
     * 재호출해도 최초 읽음 시각을 유지한다. 남이 받은 알림은 404(문서). 캐시 금지(markNotificationRead Cache-Control PrivateNoStore).
     */
    @PutMapping(ApiPaths.V1 + "/me/notifications/{notificationId}/read")
    public ResponseEntity<NotificationPageResponse.Item> markRead(MemberPrincipal member, @PathVariable UUID notificationId) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(myNotificationsService.markRead(member.profileId(), notificationId));
    }
}

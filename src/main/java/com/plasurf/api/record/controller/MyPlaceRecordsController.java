package com.plasurf.api.record.controller;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.record.dto.MyPlaceRecordPageResponse;
import com.plasurf.api.record.entity.MyPlaceRecordFilter;
import com.plasurf.api.record.service.MyPlaceRecordsService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/records.yaml listMyPlaceRecords, design/api/places-and-records.md "내 장소 기록 목록 조회" */
@RestController
@RequiredArgsConstructor
public class MyPlaceRecordsController {

    private final MyPlaceRecordsService myPlaceRecordsService;

    /**
     * 회원 권한: MemberPrincipal 인자(MemberPrincipalResolver)가 토큰, 계정, 토큰 프로필을 확인한다(401, 토큰 프로필이 삭제됐으면 409).
     * 확인 순서: 인증(401) → limit → view와 필터(모두 400 VALIDATION_FAILED) → cursor(400 INVALID_CURSOR). limit을 cursor보다 먼저
     * 보는 것은 다른 목록과 같다. 커서 범위가 조회 조건에 달려 있어 조건을 먼저 확정한다.
     * 본인 기록이라 캐시 금지(records.yaml listMyPlaceRecords Cache-Control PrivateNoStore).
     *
     * q는 요청의 원문 값 목록으로 읽는다. 문자열 인자로 받으면 여러 번 보낸 값을 Spring이 쉼표로 이어 붙여 "a,b"를 찾고, 배열 인자로
     * 받으면 값 하나인 "a,b"를 쉼표로 나눈다. 다른 쿼리는 이어 붙인 값이 정한 값이 아니라 400이 되지만 q는 자유 문자열이라 여러 번 보낸
     * 경우를 따로 거절한다. 문서에 없는 경우라 공통 형식 오류(VALIDATION_FAILED)로 둔다.
     */
    @GetMapping(ApiPaths.V1 + "/me/place-records")
    public ResponseEntity<MyPlaceRecordPageResponse> list(MemberPrincipal member,
            @RequestParam(required = false) String view, @RequestParam(required = false) String visitStatus,
            @RequestParam(required = false) String visibility,
            @RequestParam(required = false) String cursor, @RequestParam(required = false) String limit, HttpServletRequest request) {
        PageLimit pageLimit = PageLimit.parse(limit);
        String[] q = request.getParameterValues("q");
        if (q != null && q.length > 1) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        MyPlaceRecordFilter filter = MyPlaceRecordFilter.parse(view, visitStatus, visibility, q == null ? null : q[0]);
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(myPlaceRecordsService.list(member.profileId(), filter, cursor, pageLimit));
    }
}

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
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/records.yaml listMyPlaceRecords, design/api/places-and-records.md "내 장소 기록 목록 조회" */
@RestController
@RequiredArgsConstructor
public class MyPlaceRecordsController {

    private final MyPlaceRecordsService myPlaceRecordsService;

    /**
     * 회원 권한: MemberPrincipal 인자(MemberPrincipalResolver)가 토큰, 계정, 토큰 프로필을 확인한다(401, 토큰 프로필이 삭제됐으면 409).
     * 검사 순서(places-and-records "내 장소 기록 목록 조회", plasurf-docs dfdee73): 인증(401) → limit → 조회 조건(view, visitStatus,
     * visibility, q) → cursor. 처음 어긋난 것을 반환한다. 같은 쿼리를 여러 번 보내면 그 쿼리 차례에서 400 VALIDATION_FAILED다.
     * cursor 중복도 디코딩 전에 VALIDATION_FAILED로 막는다. 커서 범위가 조회 조건에 달려 있어 조건을 먼저 확정한다.
     * 본인 기록이라 캐시 금지(records.yaml listMyPlaceRecords Cache-Control PrivateNoStore).
     *
     * 쿼리를 @RequestParam이 아니라 요청의 원문 값 목록으로 읽는 이유: 문자열 인자는 여러 번 보낸 값을 Spring이 쉼표로 이어 붙여
     * 넘기고(중복인지 알 수 없다), 배열 인자는 값 하나인 "a,b"를 쉼표로 나눈다. 이어 붙인 값은 limit, view 등에서는 우연히 형식 오류가
     * 되지만 cursor에서는 INVALID_CURSOR가 됐다(PR #59 리뷰). 중복 검사를 이 컨트롤러에 두고 공통 PageLimit은 바꾸지 않는다.
     * 다른 목록 API의 중복 처리는 그대로다.
     */
    @GetMapping(ApiPaths.V1 + "/me/place-records")
    public ResponseEntity<MyPlaceRecordPageResponse> list(MemberPrincipal member, HttpServletRequest request) {
        PageLimit limit = PageLimit.parse(single(request, "limit"));
        MyPlaceRecordFilter filter = MyPlaceRecordFilter.parse(single(request, "view"), single(request, "visitStatus"),
                single(request, "visibility"), single(request, "q"));
        String cursor = single(request, "cursor");
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, CacheHeaders.PRIVATE_NO_STORE)
                .body(myPlaceRecordsService.list(member.profileId(), filter, cursor, limit));
    }

    /**
     * @return 쿼리 원문 값. 보내지 않았으면 null
     * @throws ApiException 400 VALIDATION_FAILED: 같은 이름을 여러 번 보냈다
     */
    private static String single(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        if (values == null) {
            return null;
        }
        if (values.length > 1) {
            throw new ApiException(ErrorCode.VALIDATION_FAILED);
        }
        return values[0];
    }
}

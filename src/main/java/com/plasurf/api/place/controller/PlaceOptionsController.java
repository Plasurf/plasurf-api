package com.plasurf.api.place.controller;

import com.plasurf.api.common.web.ApiPaths;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.place.dto.PlaceOptionsResponse;
import com.plasurf.api.place.service.PlaceOptionsService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 근거: plasurf-docs design/api/openapi/member/places.yaml getPlaceOptions, design/api/places-and-records.md "장소 분류와 저장 아이콘 조회" */
@RestController
@RequiredArgsConstructor
public class PlaceOptionsController {

    private final PlaceOptionsService placeOptionsService;
    private final MemberPrincipalResolver memberPrincipalResolver;

    /**
     * 공용(security: {} 또는 memberBearer). Authorization 헤더가 없을 때만 비회원으로 처리하고, 헤더가 있으면 회원 요청과 같이 검증한다
     * (design/api/README.md "기본 주소와 인증": 제공된 Bearer 토큰은 오류 계약에 따라 검증, "세션 오류와 재시도": 삭제된 프로필의 JWT는
     * 공용 경로에서도 409). 응답은 회원 여부와 관계없이 같아서 검증 결과는 쓰지 않는다.
     * MemberPrincipal 인자로 받지 않는 이유: 그 인자는 헤더가 없으면 401이라 비회원 요청을 받을 수 없다(로그아웃과 같은 방식).
     * 200에는 Cache-Control을 붙이지 않는다. places.yaml getPlaceOptions의 200 헤더는 X-Request-Id뿐이다. 오류 응답의 캐시 금지는
     * GlobalExceptionHandler가 붙인다.
     */
    @GetMapping(ApiPaths.V1 + "/place-options")
    public PlaceOptionsResponse options(@RequestHeader(name = HttpHeaders.AUTHORIZATION, required = false) String authorization) {
        if (authorization != null) {
            memberPrincipalResolver.resolve(authorization);
        }
        return placeOptionsService.find();
    }
}

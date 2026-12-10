package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.MyProfilesResponse;
import com.plasurf.api.auth.repository.MyProfilesQuery;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/authentication.md "내 계정의 프로필 목록 조회" */
@Service
@RequiredArgsConstructor
public class MyProfilesService {

    private final MyProfilesQuery myProfilesQuery;

    /** 계정과 토큰 프로필 확인은 MemberPrincipalResolver가 마쳤다. 활성 계정은 활성 기본 프로필을 늘 하나 가져 목록이 비지 않는다. */
    @Transactional(readOnly = true)
    public MyProfilesResponse list(UUID accountId) {
        return new MyProfilesResponse(myProfilesQuery.findActive(accountId));
    }
}

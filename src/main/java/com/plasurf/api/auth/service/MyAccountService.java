package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.MyAccountResponse;
import com.plasurf.api.auth.repository.MyAccountQuery;
import com.plasurf.api.auth.repository.MyAccountQuery.AccountSummary;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/authentication.md "내 계정 조회" (로그인 수단은 프로필과 관계없이 계정 단위로 조회) */
@Service
@RequiredArgsConstructor
public class MyAccountService {

    private final MyAccountQuery myAccountQuery;

    /**
     * 계정과 프로필 확인은 MemberPrincipalResolver가 마쳤다. 그 사이 계정 행이 사라졌으면 같은 기준(계정 없음)으로 401이다.
     *
     * @param profileId 현재 토큰의 프로필. 확인을 마친 값을 그대로 돌려준다
     */
    @Transactional(readOnly = true)
    public MyAccountResponse find(UUID accountId, UUID profileId) {
        AccountSummary summary = myAccountQuery.find(accountId).orElseThrow(() -> new ApiException(ErrorCode.AUTHENTICATION_REQUIRED));
        // 활성 계정은 활성 기본 프로필을 늘 하나 가진다(삭제 프로필은 기본일 수 없다, V8 profiles CHECK). 없으면 데이터가 깨진 것이라 500이다.
        if (summary.defaultProfileId() == null) {
            throw new IllegalStateException("활성 기본 프로필이 없는 계정: accountId=" + accountId);
        }
        return new MyAccountResponse(accountId, summary.email(), summary.defaultProfileId(), profileId, summary.linkedProviders(),
                summary.hasPassword());
    }
}

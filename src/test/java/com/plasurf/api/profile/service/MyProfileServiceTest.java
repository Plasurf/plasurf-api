package com.plasurf.api.profile.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.profile.dto.MyProfileResponse;
import com.plasurf.api.profile.repository.MyProfileQuery;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 해석기 확인 뒤 조회 전에 프로필이 삭제된 경우. HTTP 409 테스트는 해석기에서 끝나 서비스까지 오지 않는다.
 * 기준: plasurf-docs design/api/openapi/member/profiles.yaml getMyProfile 409
 */
@DisplayName("내 프로필 조회 서비스")
class MyProfileServiceTest {

    @Test
    @DisplayName("조회 결과가 없으면 409 PROFILE_UNAVAILABLE이다")
    void failsWhenProfileIsGone() {
        MyProfileService service = new MyProfileService(new MyProfileQuery(null) {
            @Override
            public Optional<MyProfileResponse> findActive(UUID profileId) {
                return Optional.empty();
            }
        });

        ApiException thrown = catchThrowableOfType(ApiException.class, () -> service.find(UUID.randomUUID()));

        assertThat(thrown).isNotNull();
        assertThat(thrown.status()).isEqualTo(ErrorCode.PROFILE_UNAVAILABLE.status());
        assertThat(thrown.code()).isEqualTo(ErrorCode.PROFILE_UNAVAILABLE.name());
    }
}

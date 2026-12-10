package com.plasurf.api.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.token.AccessTokenVerifier.VerifiedAccessToken;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기준: plasurf-docs design/authentication.md "회원 세션과 갱신" 요청별 확인 표(일반 Access JWT 요청),
 *       design/api/README.md "세션 오류와 재시도" (plasurf-docs PR #4), design/api/authentication.md "세션 사용 규칙"
 */
@DisplayName("Access JWT 요청의 계정과 프로필 확인")
class MemberStateTest {

    private final UUID account = UUID.randomUUID();
    private final UUID session = UUID.randomUUID();
    private final UUID profile = UUID.randomUUID();
    private final VerifiedAccessToken token = new VerifiedAccessToken(account, session, profile, 2L);

    @Test
    @DisplayName("활성 계정, 같은 인증 버전, 내 활성 프로필이면 회원 정보를 만든다")
    void acceptsActiveMember() {
        MemberState state = new MemberState("ACTIVE", 2L, account, "ACTIVE");

        assertThat(state.toPrincipal(token)).isEqualTo(new MemberPrincipal(account, session, profile, token.authVersion()));
    }

    @Test
    @DisplayName("계정이 ACTIVE가 아니면 SESSION_UNAVAILABLE")
    void rejectsInactiveAccount() {
        for (String status : new String[] {"WITHDRAWAL_PENDING", "PURGING", "WITHDRAWN"}) {
            assertCode(new MemberState(status, 2L, account, "ACTIVE"), "SESSION_UNAVAILABLE");
        }
    }

    @Test
    @DisplayName("인증 버전이 다르면 SESSION_UNAVAILABLE")
    void rejectsOtherAuthVersion() {
        assertCode(new MemberState("ACTIVE", 3L, account, "ACTIVE"), "SESSION_UNAVAILABLE");
    }

    @Test
    @DisplayName("토큰 프로필이 내 삭제된 프로필이면 PROFILE_UNAVAILABLE")
    void rejectsDeletedProfile() {
        assertCode(new MemberState("ACTIVE", 2L, account, "DELETED"), "PROFILE_UNAVAILABLE");
    }

    @Test
    @DisplayName("토큰 프로필이 없거나 다른 계정 것이면 삭제됐어도 AUTHENTICATION_REQUIRED")
    void rejectsMissingOrForeignProfile() {
        assertCode(new MemberState("ACTIVE", 2L, null, null), "AUTHENTICATION_REQUIRED");
        assertCode(new MemberState("ACTIVE", 2L, UUID.randomUUID(), "ACTIVE"), "AUTHENTICATION_REQUIRED");
        assertCode(new MemberState("ACTIVE", 2L, UUID.randomUUID(), "DELETED"), "AUTHENTICATION_REQUIRED");
    }

    /** 계정을 먼저 본다. 탈퇴 예약 계정이면 프로필 상태와 관계없이 세션을 쓸 수 없다. */
    @Test
    @DisplayName("계정과 프로필이 모두 틀리면 계정 오류가 먼저다")
    void checksAccountFirst() {
        assertCode(new MemberState("WITHDRAWAL_PENDING", 2L, account, "DELETED"), "SESSION_UNAVAILABLE");
    }

    private void assertCode(MemberState state, String code) {
        assertThatThrownBy(() -> state.toPrincipal(token))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).as("오류 코드").isEqualTo(code));
    }
}

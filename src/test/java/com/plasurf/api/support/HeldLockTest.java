package com.plasurf.api.support;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** 동시 실행 테스트의 전제를 확인한다. 잠그지 못한 채 넘어가면 요청이 기다리지 않아도 테스트가 우연히 통과할 수 있다(PR #82, #83 리뷰). */
@DisplayName("테스트용 잠금 도우미")
class HeldLockTest {

    private static final String LOCK = "SELECT pg_advisory_xact_lock(20261214)";

    /** 컨테이너를 띄우는 시간이 아래 제한 시간에 들어가지 않게 먼저 띄운다. */
    @BeforeAll
    static void startDatabase() {
        PostgresTestDatabase.migrateJdbc();
    }

    @Test
    // 별도 스레드로 재는 이유: 제한 시간이 빠지면 DB 응답을 기다리는데, 같은 스레드에서는 끊지 못해 실패하지 않고 멈춘다(직접 확인, 2026-12-14).
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @DisplayName("다른 연결이 이미 잠갔으면 기다리다 실패를 바로 알린다")
    void failsWhenAlreadyLocked() throws Exception {
        try (HeldLock held = HeldLock.on(LOCK)) {
            assertThatThrownBy(() -> HeldLock.on(LOCK).close())
                    .isInstanceOf(AssertionError.class)
                    .hasMessage("잠금을 얻지 못했다");
        }
    }
}

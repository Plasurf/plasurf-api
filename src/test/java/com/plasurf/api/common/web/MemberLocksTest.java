package com.plasurf.api.common.web;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.support.FixedTestClock;
import com.plasurf.api.support.PostgresTestDatabase;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 기준: plasurf-docs design/data-model.md media(계정 행을 먼저 잠그고 커밋까지 유지). 잠금이 실제로 다른 트랜잭션을 기다리게 하는지는
 * MyPlaceRecordPatchControllerTest와 PostWriteControllerTest가 HTTP로 확인한다.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import({PostgresTestDatabase.class, FixedTestClock.class})
@DisplayName("계정과 프로필 행 잠금")
class MemberLocksTest {

    @Autowired
    MemberLocks memberLocks;

    @Autowired
    PlatformTransactionManager transactionManager;

    /** 가설: 트랜잭션 없이 부르면 문장이 끝나자마자 잠금이 풀리는데도 성공한 것처럼 보인다(PR #71 2차 리뷰). */
    @Test
    @DisplayName("트랜잭션 밖에서 부르면 IllegalTransactionStateException이다")
    void requiresTransaction() {
        assertThatThrownBy(() -> memberLocks.lockAccount(UUID.randomUUID())).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> memberLocks.lockAccountAgainstLogin(UUID.randomUUID())).isInstanceOf(IllegalTransactionStateException.class);
        assertThatThrownBy(() -> memberLocks.holdProfile(UUID.randomUUID())).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    @DisplayName("트랜잭션 안에서는 행이 없어도 예외를 내지 않는다(판정은 이어지는 다시 확인이 한다)")
    void toleratesMissingRows() {
        assertThatCode(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            memberLocks.lockAccount(UUID.randomUUID());
            memberLocks.lockAccountAgainstLogin(UUID.randomUUID());
            memberLocks.holdProfile(UUID.randomUUID());
        })).doesNotThrowAnyException();
    }
}

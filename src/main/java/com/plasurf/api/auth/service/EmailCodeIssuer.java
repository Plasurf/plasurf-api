package com.plasurf.api.auth.service;

import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.VerificationCode;
import com.plasurf.api.auth.repository.EmailVerificationRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.infra.mail.EmailCodeDelivery;
import com.plasurf.api.infra.mail.EmailCodePurpose;
import com.plasurf.api.infra.mail.EmailSendResult;
import java.time.Clock;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 이메일 코드 발송의 공통 흐름. 트랜잭션 세 개로 나눈다.
 *
 * 1. 대상과 한도 확인, PENDING 등록 (부르는 쪽이 정한다)
 * 2. 트랜잭션 밖에서 제한 시간을 두고 발송 → 결과 기록. 접수 건은 활성화가 실패해도 한도에 들어가야 해서 따로 커밋한다.
 * 3. 대상을 잠그고 다시 확인한 뒤 새 코드 활성화와 이전 코드 무효화 (부르는 쪽이 정한다)
 *
 * 근거: plasurf-docs design/authentication.md "이메일 확인과 발송" 1~4, design/api/README.md "이메일 코드 오류"
 * 주의: 이메일과 코드는 로그와 예외 메시지에 넣지 않는다 (docs/code-guide.md "9. 로그").
 */
@Component
@RequiredArgsConstructor
class EmailCodeIssuer {

    private final EmailVerificationRepository emailVerificationRepository;
    private final EmailCodeDelivery delivery;
    private final TransactionTemplate transaction;
    private final Clock clock;

    /**
     * 부르는 쪽 트랜잭션 밖에서 부른다. 안에서 부르면 세 단계가 한 트랜잭션이 되어 발송을 기다리는 동안 잠금을 쥐고 있게 된다. 그래서 거절한다(NEVER).
     * 값을 돌려주는 이유: 응답의 challengeId와 만료 시각은 활성화한 행에만 있다.
     *
     * @param purpose 메일 문구를 정한다
     * @param register 첫 트랜잭션에서 부른다. 대상과 한도를 확인하고 PENDING 행을 저장해 돌려준다
     * @param activate 마지막 트랜잭션에서 부른다. 활성화하지 않았으면 false
     * @throws ApiException 503 EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE(발송 실패, 접수 미확인, 활성화 실패). 두 함수가 던진 ApiException은 그대로 나간다
     */
    @Transactional(propagation = Propagation.NEVER)
    EmailVerification issue(EmailCodePurpose purpose, Function<VerificationCode, EmailVerification> register,
            Predicate<EmailVerification> activate) {
        VerificationCode code = VerificationCode.generate();
        EmailVerification pending = transaction.execute(status -> register.apply(code));
        UUID id = pending.getId();

        EmailSendResult result = delivery.deliver(purpose, pending.getEmail(), code.value());
        try {
            transaction.executeWithoutResult(status -> emailVerificationRepository.findById(id).orElseThrow()
                    .recordSendResult(result, clock.instant()));
        } catch (DataAccessException | TransactionException e) {
            // 문서: 접수 미확인도 503. 행은 PENDING으로 남아 집계 상한까지 한도에 들어가고, 기존 활성 코드는 건드리지 않았다(PR #20 2차 리뷰).
            throw new ApiException(ErrorCode.EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE);
        }
        if (result != EmailSendResult.ACCEPTED) {
            throw new ApiException(ErrorCode.EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE);
        }

        EmailVerification active;
        try {
            active = transaction.execute(status -> {
                EmailVerification accepted = emailVerificationRepository.findById(id).orElseThrow();
                return activate.test(accepted) ? accepted : null;
            });
        } catch (DataAccessException | TransactionException e) {
            // 문서: 활성화 실패도 503. 접수 기록은 이미 커밋돼 한도에 들어간다.
            throw new ApiException(ErrorCode.EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE);
        }
        if (active == null) {
            throw new ApiException(ErrorCode.EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE);
        }
        return active;
    }
}

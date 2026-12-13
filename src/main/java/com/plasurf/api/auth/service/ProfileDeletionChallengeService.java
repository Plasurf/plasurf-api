package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.EmailChallengeResponse;
import com.plasurf.api.auth.entity.Account;
import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.MemberSession;
import com.plasurf.api.auth.entity.VerificationCode;
import com.plasurf.api.auth.repository.AccountRepository;
import com.plasurf.api.auth.repository.EmailVerificationRepository;
import com.plasurf.api.auth.repository.MemberSessionRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.MemberLocks;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import com.plasurf.api.infra.mail.EmailCodeDelivery;
import com.plasurf.api.infra.mail.EmailCodePurpose;
import com.plasurf.api.profile.entity.Profile;
import com.plasurf.api.profile.entity.ProfileStatus;
import com.plasurf.api.profile.repository.ProfileRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 프로필 삭제 코드 발송. 발송 순서와 트랜잭션 경계는 EmailCodeIssuer가 맡고, 여기서는 계정, 세션, 대상 프로필과 한도를 확인한다.
 *
 * 근거: plasurf-docs design/api/profiles.md "프로필 삭제 코드 발송", design/authentication.md "이메일 확인과 발송" 1~4,
 *       policies/product-policy.md "이메일 본인 확인"
 * 주의: 이메일과 코드는 로그와 예외 메시지에 넣지 않는다 (docs/code-guide.md "9. 로그").
 */
@Service
@RequiredArgsConstructor
public class ProfileDeletionChallengeService {

    private final MemberLocks memberLocks;
    private final MemberPrincipalResolver memberPrincipalResolver;
    private final MemberSessionRepository memberSessionRepository;
    private final AccountRepository accountRepository;
    private final ProfileRepository profileRepository;
    private final EmailVerificationRepository emailVerificationRepository;
    private final EmailCodeDigester digester;
    private final EmailCodeDelivery delivery;
    private final EmailCodeIssuer emailCodeIssuer;
    private final Clock clock;

    /**
     * 마지막 활성 프로필이어도 보낸다. 마지막인지는 삭제를 확정할 때 확인한다(문서).
     * 값을 돌려주는 이유: 응답의 challengeId와 만료 시각은 활성화한 행에만 있다.
     *
     * @throws ApiException 401 SESSION_UNAVAILABLE, 404 NOT_FOUND(없거나 다른 계정 소유), 409 PROFILE_UNAVAILABLE(삭제됨),
     *         429 EMAIL_CHALLENGE_RATE_LIMITED, 503 EMAIL_CHALLENGE_DELIVERY_UNAVAILABLE
     */
    public EmailChallengeResponse send(MemberPrincipal member, UUID profileId) {
        return EmailChallengeResponse.from(emailCodeIssuer.issue(EmailCodePurpose.PROFILE_DELETE,
                code -> register(member, profileId, code), verification -> activate(member, verification)));
    }

    private EmailVerification register(MemberPrincipal member, UUID profileId, VerificationCode code) {
        Instant now = lockUsable(member, profileId);
        List<Instant> sendTimes = emailVerificationRepository.findProfileDeletionSendTimes(
                member.accountId(), now.minus(EmailVerification.SEND_WINDOW));
        EmailVerification.retryAfter(sendTimes, now).ifPresent(wait -> {
            throw new ApiException(ErrorCode.EMAIL_CHALLENGE_RATE_LIMITED, wait);
        });
        Account account = accountRepository.findById(member.accountId()).orElseThrow();
        return emailVerificationRepository.save(EmailVerification.pendingForProfileDeletion(
                profileId, member.sessionId(), account.getEmail(), digester.digest(code), now.plus(delivery.timeout())));
    }

    /**
     * 발송하는 동안 로그아웃했거나 프로필이 지워졌으면 활성화하지 않고 요청 처음과 같은 오류(401, 409)로 답한다.
     * 접수 기록은 앞 트랜잭션에서 이미 커밋돼 한도에 남는다.
     */
    private boolean activate(MemberPrincipal member, EmailVerification verification) {
        Instant now = lockUsable(member, verification.getTargetId());
        return verification.activateReplacing(
                emailVerificationRepository.findIssuedForProfileDeletion(verification.getTargetId(), member.sessionId()), now);
    }

    /**
     * 계정 행과 세션 행을 차례로 잠그고 세션, 계정, 대상 프로필을 다시 확인한다.
     * 계정 행: 같은 계정의 발송을 한 줄로 세워 한도를 지킨다. 프로필 삭제와 계정 파기도 계정 행을 먼저 잠그므로(design/data-model.md media)
     *   대상 프로필은 따로 잠그지 않아도 커밋까지 상태가 바뀌지 않는다.
     * 세션 행: 로그아웃과 갱신은 세션과 갱신 토큰만 잠그고 계정 행을 기다리지 않아 서로 기다리는 고리가 생기지 않는다.
     *
     * @return 잠금을 모두 얻은 뒤의 시각. 먼저 읽으면 기다리는 동안 만료된 세션이 옛 시각으로 통과한다
     */
    private Instant lockUsable(MemberPrincipal member, UUID profileId) {
        memberLocks.lockAccount(member.accountId());
        Optional<MemberSession> session = memberSessionRepository.findByIdForUpdate(member.sessionId());
        Instant now = clock.instant();
        session.filter(found -> found.getAccountId().equals(member.accountId()) && found.isUsableAt(now))
                .orElseThrow(() -> new ApiException(ErrorCode.SESSION_UNAVAILABLE));
        memberPrincipalResolver.recheck(member);
        Profile target = profileRepository.findById(profileId)
                .filter(found -> found.getAccountId().equals(member.accountId()))
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        if (target.getStatus() != ProfileStatus.ACTIVE) {
            throw new ApiException(ErrorCode.PROFILE_UNAVAILABLE);
        }
        return now;
    }
}

package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.LinkStatusResponse;
import com.plasurf.api.auth.entity.Account;
import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.LinkToken;
import com.plasurf.api.auth.entity.MemberSession;
import com.plasurf.api.auth.entity.PasswordCredential;
import com.plasurf.api.auth.repository.AccountRepository;
import com.plasurf.api.auth.repository.EmailVerificationRepository;
import com.plasurf.api.auth.repository.PasswordCredentialRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.MemberLocks;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 이메일 링크로 회원 비밀번호를 설정한다: 링크 사전 확인과 새 비밀번호 설정. 링크 요청과 발송은 PasswordResetRequestService다.
 * 근거: plasurf-docs design/api/authentication.md "회원 비밀번호 설정 링크 사전 확인", "새 비밀번호 설정",
 *       design/authentication.md "비밀번호 설정과 재설정"
 * 주의: 토큰과 비밀번호를 로그와 예외 메시지에 넣지 않는다(docs/code-guide.md "9. 로그").
 */
@Service
@RequiredArgsConstructor
public class PasswordResetService {

    private final EmailVerificationRepository emailVerificationRepository;
    private final AccountRepository accountRepository;
    private final PasswordCredentialRepository passwordCredentialRepository;
    private final MemberLocks memberLocks;
    private final AccountAccessRevoker accountAccessRevoker;
    private final EmailCodeDigester digester;
    private final PasswordPolicy passwordPolicy;
    private final PasswordHasher passwordHasher;
    private final Clock clock;

    /**
     * 링크를 쓸 수 있으면 만료 시각을 돌려준다. 읽기 전용 트랜잭션이라 링크 행(verified_at, consumed_at, expires_at)을 바꾸지 않는다(문서).
     * 잠그지 않는다: 바꾸는 것이 없고, 확인 직후 바뀌어도 제출이 다시 확인한다.
     * 제출과 같이 재설정 링크 행만 찾고 검증값이 맞을 때만 계정을 읽는다(PR #91 자동 리뷰 2회차). 다른 용도의 행 ID로는 계정에 닿지 않는다.
     */
    @Transactional(readOnly = true)
    public LinkStatusResponse findLinkStatus(String rawToken) {
        LinkToken token = LinkToken.parse(rawToken).orElseThrow(PasswordResetService::linkInvalid);
        UUID accountId = findAccountIdOf(token, digester.digest(token));
        EmailVerification link = emailVerificationRepository.findById(token.verificationId()).orElseThrow(PasswordResetService::linkInvalid);
        Account account = accountRepository.findById(accountId).orElseThrow(PasswordResetService::linkInvalid);
        if (!link.isUsablePasswordResetLinkFor(account, clock.instant())) {
            throw linkInvalid();
        }
        return new LinkStatusResponse(link.getExpiresAt());
    }

    /**
     * 새 비밀번호를 저장하고 링크를 소비하며 계정의 모든 세션, 갱신 토큰, Access JWT를 무효로 만든다. 모두 한 트랜잭션이다(문서).
     *
     * 잠금 순서: 링크의 대상 계정 ID와 검증값만 읽는다(잠금 없음, 비밀이 틀리면 여기서 404) → 계정 행 → 링크 행 → 세션 → 갱신 토큰(AccountAccessRevoker).
     *   계정은 진행 중인 로그인도 기다리게 하는 lockAccountAgainstLogin으로 잠근다. 로그인이 만드는 세션까지 폐기하기 위해서다.
     *   계정을 먼저 잠그는 것은 프로필 삭제, 코드 발송(MemberSessionGuard: 계정 → 세션)과 같다.
     *   같은 링크의 두 제출은 계정 잠금에서 한 줄로 서고, 뒤 제출은 앞 제출이 커밋한 consumed_at을 읽고 404로 끝난다.
     * 시각은 잠금을 모두 얻은 뒤에 읽고, 그 뒤에 검사를 차례로 한다. 링크 만료와 복구 마감은 맨 뒤에 본다(PR #84 리뷰:
     *   잠금마다 검사하면 뒤 잠금을 기다리는 사이 만료된 링크가 통과한다).
     * 오류 순서: 링크(404) → 비밀번호 정책(400). 문서가 "유효한 링크에" 정책 오류를 준다고 해서 링크를 먼저 본다.
     *   400은 예외로 롤백되어 링크를 소비하지 않으므로 같은 링크로 다시 제출할 수 있다(문서).
     * 해시는 정책을 통과한 뒤 잠금 안에서 만든다. Argon2id(수십 ms) 동안 이 계정의 다른 쓰기가 기다리지만, 가입 완료와 같고
     *   형식이 틀리거나 쓸 수 없는 링크에는 해시 비용을 쓰지 않는다.
     * 탈퇴 예약 계정은 상태와 복구 마감을 바꾸지 않는다(문서: 재설정이 끝난 계정은 원래 예약 상태와 복구 마감 시각을 가진다).
     */
    @Transactional
    public void reset(String rawToken, String password) {
        LinkToken token = LinkToken.parse(rawToken).orElseThrow(PasswordResetService::linkInvalid);
        byte[] digest = digester.digest(token);
        // 비밀이 틀린 토큰은 잠그기 전에 끝낸다. 링크 ID만 아는 요청이 계정과 세션 잠금을 붙잡지 못하게 한다(PR #91 자동 리뷰 1회차).
        // 검증값은 발급 뒤 바뀌지 않지만 잠근 뒤에도 다시 비교한다(아래).
        UUID accountId = findAccountIdOf(token, digest);
        memberLocks.lockAccountAgainstLogin(accountId);
        Account account = accountRepository.findById(accountId).orElseThrow(PasswordResetService::linkInvalid);
        EmailVerification link = emailVerificationRepository.lockForPasswordReset(token.verificationId(), accountId)
                .orElseThrow(PasswordResetService::linkInvalid);
        AccountAccessRevoker.LockedAccess access = accountAccessRevoker.lock(accountId);

        Instant now = clock.instant();
        if (!link.matches(digest) || !link.isUsablePasswordResetLinkFor(account, now)) {
            throw linkInvalid();
        }
        passwordPolicy.check(password).ifPresent(rejection -> {
            throw new ApiException(ErrorCode.PASSWORD_INVALID, "password", rejection.name());
        });

        String hash = passwordHasher.hash(password);
        // 소셜 전용 계정은 비밀번호 행이 없어 첫 비밀번호를 만든다(문서). 계정 행을 잠갔으니 그 사이에 다른 요청이 만들지 않는다.
        passwordCredentialRepository.findById(accountId).ifPresentOrElse(
                credential -> credential.replace(hash, now),
                () -> passwordCredentialRepository.save(new PasswordCredential(accountId, hash, now)));
        link.markVerified(now);
        link.consume(now);
        access.revokeAll(account, MemberSession.RevokeReason.PASSWORD_RESET, now);
    }

    /** 재설정 링크 행(PASSWORD_RESET, ACCOUNT)의 검증값이 맞으면 대상 계정 ID. 잠그지 않고 엔티티도 불러오지 않는다. 아니면 404 */
    private UUID findAccountIdOf(LinkToken token, byte[] digest) {
        return emailVerificationRepository.findPasswordResetTarget(token.verificationId())
                .filter(target -> target.matches(digest))
                .map(EmailVerificationRepository.PasswordResetTarget::getAccountId)
                .orElseThrow(PasswordResetService::linkInvalid);
    }

    private static ApiException linkInvalid() {
        return new ApiException(ErrorCode.LINK_INVALID);
    }
}

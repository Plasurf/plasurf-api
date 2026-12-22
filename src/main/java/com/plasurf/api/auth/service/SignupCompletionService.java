package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.CreatedAccount;
import com.plasurf.api.auth.entity.Account;
import com.plasurf.api.auth.entity.AccountConsent;
import com.plasurf.api.auth.entity.ConsentDocumentVersion;
import com.plasurf.api.auth.entity.EmailVerification;
import com.plasurf.api.auth.entity.PasswordCredential;
import com.plasurf.api.auth.entity.SignupSession;
import com.plasurf.api.auth.repository.AccountConsentRepository;
import com.plasurf.api.auth.repository.AccountRepository;
import com.plasurf.api.auth.repository.ConsentDocumentVersionRepository;
import com.plasurf.api.auth.repository.EmailVerificationRepository;
import com.plasurf.api.auth.repository.PasswordCredentialRepository;
import com.plasurf.api.auth.repository.SignupSessionRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.token.RandomToken;
import com.plasurf.api.profile.entity.Profile;
import com.plasurf.api.profile.entity.Username;
import com.plasurf.api.profile.repository.ProfileRepository;
import com.plasurf.api.profile.service.UsernameAvailabilityService;
import java.time.Clock;
import java.time.Instant;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 이메일 가입 완료. 가입 세션과 확인 결과를 소비하고 계정, 기본 프로필, 동의, 비밀번호, 회원 세션과 갱신 토큰을 한 트랜잭션에서 만든다.
 * 오류로 끝나면 모두 되돌린다. 그래서 SIGNUP_EMAIL_IN_USE에서도 가입 세션이 남아 다른 이메일로 다시 확인할 수 있다.
 *
 * 근거: plasurf-docs design/api/authentication.md "가입 완료", "가입 완료 조건", design/authentication.md "회원 가입과 동의"
 * 확인 순서는 문서에 없어 정했다(2026-12-10): 세션(401) → 입력 형식(400: 사용자명, 닉네임, 비밀번호) → 확인 결과, 동의, 사용자명, 이메일(409).
 *   입력을 고치면 되는 오류를 상태 충돌보다 먼저 알린다.
 * 사용자명의 재사용 제한은 프로필을 저장한 뒤에 한 번 더 확인한다(2026-12-22). 이유는 complete의 주석.
 * 주의: 사용자명, 이메일, 비밀번호는 로그와 예외 메시지에 넣지 않는다(docs/code-guide.md "9. 로그").
 */
@Service
@RequiredArgsConstructor
public class SignupCompletionService {

    /** 근거: plasurf-infra migrations V8 (이메일과 사용자명의 고유 인덱스) */
    private static final String EMAIL_UNIQUE = "uq_accounts_email";
    private static final String USERNAME_UNIQUE = "uq_profiles_username";

    private final SignupSessionRepository signupSessionRepository;
    private final EmailVerificationRepository emailVerificationRepository;
    private final ConsentDocumentVersionRepository consentDocumentVersionRepository;
    private final AccountRepository accountRepository;
    private final AccountConsentRepository accountConsentRepository;
    private final PasswordCredentialRepository passwordCredentialRepository;
    private final ProfileRepository profileRepository;
    private final UsernameAvailabilityService usernameAvailabilityService;
    private final PasswordPolicy passwordPolicy;
    private final PasswordHasher passwordHasher;
    private final MemberSessionService memberSessionService;
    private final Clock clock;

    /**
     * @param token 가입 쿠키 값
     * @param consents 제출한 동의 문서 버전. 지금 적용 중인 필수 문서 목록과 정확히 같아야 한다
     */
    @Transactional
    public CreatedAccount complete(String token, String rawUsername, String rawNickname, String password,
            Set<ConsentDocumentVersion.Key> consents) {
        SignupSession session = lockSession(token);
        Username username = Username.normalize(rawUsername);
        username.requireAllowed();
        String nickname = Profile.normalizeNickname(rawNickname);
        passwordPolicy.check(password).ifPresent(rejection -> {
            throw new ApiException(ErrorCode.PASSWORD_INVALID, "password", rejection.name());
        });

        Instant now = clock.instant();
        EmailVerification verification = emailVerificationRepository.findIssuedForSignup(session.getId()).stream()
                .filter(EmailVerification::hasUsableVerification)
                .findFirst()
                .orElseThrow(() -> new ApiException(ErrorCode.SIGNUP_EMAIL_VERIFICATION_REQUIRED));
        Set<ConsentDocumentVersion.Key> required = consentDocumentVersionRepository.findInEffectAt(now).stream()
                .map(document -> new ConsentDocumentVersion.Key(document.getConsentCode(), document.getVersion()))
                .collect(Collectors.toSet());
        if (!required.equals(consents)) {
            throw new ApiException(ErrorCode.SIGNUP_CONSENTS_CHANGED);
        }
        if (!usernameAvailabilityService.isFree(username)) {
            throw new ApiException(ErrorCode.USERNAME_UNAVAILABLE);
        }
        if (emailVerificationRepository.existsAccountWithEmail(verification.getEmail())) {
            throw new ApiException(ErrorCode.SIGNUP_EMAIL_IN_USE);
        }

        Account account;
        Profile profile;
        try {
            // 위 확인과 저장 사이에 다른 가입이 같은 이메일이나 사용자명을 커밋하면 고유 인덱스가 막는다. 그 위반을 같은 409로 바꾼다.
            // 근거: design/authentication.md "회원 가입과 동의" 2 (DB 고유 제약으로 동시 가입을 막는다)
            account = accountRepository.saveAndFlush(Account.register(verification.getEmail(), verification.getVerifiedAt(), now));
            profile = profileRepository.saveAndFlush(Profile.createDefault(account.getId(), username, nickname, now));
        } catch (DataIntegrityViolationException e) {
            throw conflictFor(e);
        }
        // 저장 뒤에 재사용 제한을 다시 확인한다. 저장 전 확인(isFree) 뒤에 다른 프로필이 이 이름을 쓰고 있었다면 위 저장은 그 커밋을 고유 인덱스에서
        // 기다린다. 그 프로필이 이름을 돌려주며 예약을 남기고 커밋하면 저장이 성공하므로, 쓴 뒤에 읽어야 예약이 반드시 보인다.
        // 근거: design/data-model.md profile_username_reservations (같은 이름의 확인, 사용, 반환을 직렬화한다). 프로필 수정의 ProfileWriteService.takingUsername과 같은 이유다.
        // 비밀번호 해시는 느려서 거절될 요청에 쓰지 않도록 이 확인 뒤에 둔다. 거절하면 이 트랜잭션이 통째로 되돌아간다.
        if (usernameAvailabilityService.isReserved(username)) {
            throw new ApiException(ErrorCode.USERNAME_UNAVAILABLE);
        }
        required.forEach(document -> accountConsentRepository.save(new AccountConsent(account.getId(), document, now)));
        passwordCredentialRepository.save(new PasswordCredential(account.getId(), passwordHasher.hash(password), now));
        verification.consume(now);
        session.consume(now);
        // 근거: design/authentication.md "회원 가입과 동의" 2 (성공 후 기본 프로필의 Access JWT와 갱신 쿠키를 발급한다)
        return new CreatedAccount(account.getId(), profile.getId(),
                memberSessionService.open(account.getId(), profile.getId(), account.getAuthVersion(), now));
    }

    /**
     * 같은 가입 쿠키로 동시에 완료하면 뒤 요청은 앞 요청의 커밋을 기다렸다가 소비된 세션을 보고 401로 끝난다.
     * 쿠키 없음, 모르는 토큰, 만료, 소비는 SignupSessionService.findUsable과 같은 401이다.
     */
    private SignupSession lockSession(String token) {
        if (token == null || token.isEmpty()) {
            throw new ApiException(ErrorCode.SIGNUP_SESSION_UNAVAILABLE);
        }
        // 시각은 잠금을 얻은 뒤에 읽는다. 먼저 읽으면 기다리는 동안 만료된 세션이 옛 시각으로 통과한다.
        return signupSessionRepository.lockBySessionTokenHash(RandomToken.hashOf(token))
                .filter(session -> session.isUsableAt(clock.instant()))
                .orElseThrow(() -> new ApiException(ErrorCode.SIGNUP_SESSION_UNAVAILABLE));
    }

    private static ApiException conflictFor(DataIntegrityViolationException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConstraintViolationException violation) {
                if (EMAIL_UNIQUE.equals(violation.getConstraintName())) {
                    return new ApiException(ErrorCode.SIGNUP_EMAIL_IN_USE);
                }
                if (USERNAME_UNIQUE.equals(violation.getConstraintName())) {
                    return new ApiException(ErrorCode.USERNAME_UNAVAILABLE);
                }
            }
        }
        throw e;
    }
}

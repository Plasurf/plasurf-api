package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.ConsentDocumentResponse;
import com.plasurf.api.auth.dto.SignupStatusResponse;
import com.plasurf.api.auth.dto.StartedSignupSession;
import com.plasurf.api.auth.entity.SignupSession;
import com.plasurf.api.auth.repository.EmailVerificationRepository;
import com.plasurf.api.auth.repository.SignupSessionRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.token.RandomToken;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class SignupSessionService {

    private final SignupSessionRepository signupSessionRepository;
    private final RequiredConsentDocuments requiredConsentDocuments;
    private final EmailVerificationRepository emailVerificationRepository;
    private final Clock clock;

    /**
     * 가입 쿠키가 이미 있어도 늘 새 세션을 만든다. 옛 세션은 건드리지 않고 만료 뒤 worker가 지운다.
     * 근거: plasurf-docs design/api/openapi/member/signup.yaml startSignup ("가입 세션과 전용 쿠키를 발급했다"),
     *       재시작 처리는 design/api/authentication.md "가입 세션 시작".
     * 값을 돌려주는 이유: 토큰 원문은 DB에 없어서 여기서 돌려주지 않으면 쿠키에 실을 방법이 없다.
     */
    @Transactional
    public StartedSignupSession start() {
        RandomToken token = RandomToken.generate();
        SignupSession session = signupSessionRepository.save(SignupSession.start(token.hash(), clock.instant()));
        return new StartedSignupSession(token.value(), session.getExpiresAt());
    }

    /** 소셜 인증을 마친 사람의 가입 세션. 콜백의 로그인 처리 트랜잭션에 함께 묶인다. */
    @Transactional
    public StartedSignupSession startSocial(String provider, String providerSubject) {
        RandomToken token = RandomToken.generate();
        SignupSession session = signupSessionRepository.save(
                SignupSession.startSocial(token.hash(), provider, providerSubject, clock.instant()));
        return new StartedSignupSession(token.value(), session.getExpiresAt());
    }

    /**
     * 가입 쿠키의 세션과 지금 적용 중인 필수 동의 문서. 쿠키 없음, 모르는 토큰, 만료, 소비는 모두 같은 401이다.
     * 세션을 먼저 확인한다. 웹은 로그인하지 않은 방문자의 401만 비회원으로 보므로, 문서가 빠져도 가입 쿠키가 없으면 401이어야 한다.
     * 필수 문서가 빠져 있으면 503이다.
     * 근거: plasurf-docs design/api/authentication.md "회원 가입", "가입 진행 상태 조회"
     */
    @Transactional(readOnly = true)
    public SignupStatusResponse findCurrent(String token) {
        Instant now = clock.instant();
        SignupSession session = findUsable(token, now);
        List<ConsentDocumentResponse> consents = requiredConsentDocuments.findInEffectAt(now).stream()
                .map(ConsentDocumentResponse::from)
                .toList();
        // 코드 상태는 한 쿼리로 읽는다. 활성 코드와 확인 결과를 따로 읽으면 READ COMMITTED에서 두 조회 사이에 새 코드 활성화와 확인이
        // 끼어들어, 이전 코드의 challenge와 새 확인 결과의 emailVerified: true가 함께 나갈 수 있다(PR #25 리뷰).
        return SignupStatusResponse.of(session, emailVerificationRepository.findIssuedForSignup(session.getId()), now, consents);
    }

    /** 가입 쿠키가 필요한 API가 같이 쓴다. 쿠키 없음, 모르는 토큰, 만료, 소비는 모두 같은 401이다. */
    public SignupSession findUsable(String token, Instant now) {
        if (token == null || token.isEmpty()) {
            throw new ApiException(ErrorCode.SIGNUP_SESSION_UNAVAILABLE);
        }
        return signupSessionRepository.findBySessionTokenHash(RandomToken.hashOf(token))
                .filter(session -> session.isUsableAt(now))
                .orElseThrow(() -> new ApiException(ErrorCode.SIGNUP_SESSION_UNAVAILABLE));
    }
}

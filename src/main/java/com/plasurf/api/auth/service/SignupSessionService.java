package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.StartedSignupSession;
import com.plasurf.api.auth.entity.SignupSession;
import com.plasurf.api.auth.repository.SignupSessionRepository;
import com.plasurf.api.common.token.RandomToken;
import java.time.Clock;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class SignupSessionService {

    private final SignupSessionRepository signupSessionRepository;
    private final Clock clock;

    /**
     * 가입 쿠키가 이미 있어도 늘 새 세션을 만든다. 옛 세션은 건드리지 않고 만료 뒤 worker가 지운다.
     * 근거: plasurf-docs design/api/openapi/member/signup.yaml startSignup ("가입 세션과 전용 쿠키를 발급했다"),
     *       재시작 처리는 문서에 없어 정했다(2026-12-10).
     * 값을 돌려주는 이유: 토큰 원문은 DB에 없어서 여기서 돌려주지 않으면 쿠키에 실을 방법이 없다.
     */
    @Transactional
    public StartedSignupSession start() {
        RandomToken token = RandomToken.generate();
        SignupSession session = signupSessionRepository.save(SignupSession.start(token.hash(), clock.instant()));
        return new StartedSignupSession(token.value(), session.getExpiresAt());
    }
}

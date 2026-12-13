package com.plasurf.api.profile.service;

import java.time.Instant;
import java.util.UUID;

/**
 * 프로필을 공개로 바꿀 때 받은 대기 요청을 처리하는 쪽. 구현은 social에 있다.
 * 구현이 하나인데 인터페이스를 둔 이유: social이 이미 profile을 쓰고 있어 profile이 social을 부르면 패키지 순환이 된다(ArchitectureTest).
 * 이벤트로 알리지 않은 이유: 받는 쪽이 빠져도 조용히 지나간다. 구현이 없으면 앱이 뜨지 않는 쪽이 안전하다.
 */
public interface PendingFollowRequests {

    /**
     * 이 프로필이 받은 대기 요청을 모두 승인한다. 부르는 쪽 트랜잭션 안에서, 프로필 행을 잠근 뒤 부른다.
     *
     * @param now 승인 시각이자 팔로우 성립 시각
     */
    void approveAll(UUID targetId, Instant now);
}

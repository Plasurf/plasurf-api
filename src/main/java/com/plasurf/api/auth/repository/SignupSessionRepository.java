package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.SignupSession;
import java.util.Optional;
import java.util.UUID;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface SignupSessionRepository extends JpaRepository<SignupSession, UUID> {

    /** 쿠키 값의 해시(RandomToken.hashOf)로 찾는다. session_token_hash는 고유 인덱스다. */
    Optional<SignupSession> findBySessionTokenHash(byte[] sessionTokenHash);

    /**
     * 세션 행을 FOR UPDATE로 잠근다. 같은 세션의 코드 활성화를 한 번에 하나만 하려고 쓴다.
     * 값을 돌려주는 이유: 잠금은 행을 읽어야 걸리고, 부르는 쪽은 잠근 시각 기준으로 세션을 다시 확인한다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from SignupSession s where s.id = :id")
    Optional<SignupSession> lockById(UUID id);

    /**
     * 쿠키의 세션 행을 FOR UPDATE로 잠가 읽는다. 같은 가입 쿠키의 완료를 한 번에 하나만 하려고 쓴다.
     * 이 트랜잭션에서 세션을 처음 읽을 때 불러야 한다. 이미 읽은 세션이면 Hibernate가 잠금을 걸고도 읽어 둔 객체를 돌려준다.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select s from SignupSession s where s.sessionTokenHash = :sessionTokenHash")
    Optional<SignupSession> lockBySessionTokenHash(byte[] sessionTokenHash);
}

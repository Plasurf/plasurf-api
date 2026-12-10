package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.SignupSession;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SignupSessionRepository extends JpaRepository<SignupSession, UUID> {

    /** 쿠키 값의 해시(RandomToken.hashOf)로 찾는다. session_token_hash는 고유 인덱스다. */
    Optional<SignupSession> findBySessionTokenHash(byte[] sessionTokenHash);
}

package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.SignupSession;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface SignupSessionRepository extends JpaRepository<SignupSession, UUID> {
}

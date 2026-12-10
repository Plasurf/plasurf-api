package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.MemberSession;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MemberSessionRepository extends JpaRepository<MemberSession, UUID> {
}

package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.MemberRefreshToken;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MemberRefreshTokenRepository extends JpaRepository<MemberRefreshToken, UUID> {
}

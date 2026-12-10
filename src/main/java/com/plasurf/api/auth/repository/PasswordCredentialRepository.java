package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.PasswordCredential;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface PasswordCredentialRepository extends JpaRepository<PasswordCredential, UUID> {
}

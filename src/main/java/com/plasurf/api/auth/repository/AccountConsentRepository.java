package com.plasurf.api.auth.repository;

import com.plasurf.api.auth.entity.AccountConsent;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AccountConsentRepository extends JpaRepository<AccountConsent, AccountConsent.Key> {
}

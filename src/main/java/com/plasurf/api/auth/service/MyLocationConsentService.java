package com.plasurf.api.auth.service;

import com.plasurf.api.auth.dto.ConsentDocumentResponse;
import com.plasurf.api.auth.dto.LocationConsentResponse;
import com.plasurf.api.auth.entity.ConsentDocumentVersion;
import com.plasurf.api.auth.repository.ConsentDocumentVersionRepository;
import com.plasurf.api.auth.repository.LocationConsentRepository;
import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.web.MemberLocks;
import com.plasurf.api.common.web.MemberPrincipal;
import com.plasurf.api.common.web.MemberPrincipalResolver;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 현재 위치 기능의 동의. 계정에 붙으며, 가입 때 받은 동의(account_consents)는 보지 않는다.
 * 근거: plasurf-docs design/api/authentication.md "현재 위치 이용 동의", design/data-model.md account_location_consents
 *
 * 쓰기는 계정 행 잠금 → 다시 확인 → 시각 → 문서 → 이력 순서다. 잠금이 같은 계정의 동의와 철회를 차례로 세우고,
 * 시각을 먼저 읽으면 기다리는 동안 바뀐 시행 버전을 놓친다. 프로필을 참조하는 행이 없어 holdProfile은 부르지 않는다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MyLocationConsentService {

    private static final String CODE = "locationInformation";

    private final ConsentDocumentVersionRepository consentDocumentVersionRepository;
    private final LocationConsentRepository locationConsentRepository;
    private final MemberLocks memberLocks;
    private final MemberPrincipalResolver memberPrincipalResolver;
    private final Clock clock;

    @Transactional(readOnly = true)
    public LocationConsentResponse find(UUID accountId) {
        return findDocument(clock.instant())
                .map(document -> new LocationConsentResponse(ConsentDocumentResponse.from(document),
                        hasConsented(accountId, document.getVersion())))
                .orElseGet(() -> new LocationConsentResponse(null, false));
    }

    /**
     * @throws ApiException 503 CONSENT_DOCUMENT_UNAVAILABLE, 409 LOCATION_CONSENT_CHANGED,
     *         401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE
     */
    @Transactional
    public LocationConsentResponse accept(MemberPrincipal member, String version) {
        lockMember(member);
        Instant now = clock.instant();
        ConsentDocumentVersion document = findDocument(now).orElseThrow(() -> {
            // 운영자가 문서를 등록해야 풀린다. 보낸 버전은 남기지 않는다.
            log.error("적용 중인 위치정보 이용약관이 없어 현재 위치 동의를 막는다: code={}", CODE);
            return new ApiException(ErrorCode.CONSENT_DOCUMENT_UNAVAILABLE);
        });
        if (!document.getVersion().equals(version)) {
            throw new ApiException(ErrorCode.LOCATION_CONSENT_CHANGED);
        }
        UUID accountId = member.accountId();
        if (!hasConsented(accountId, version)) {
            // 종료되지 않은 행은 계정당 하나라 옛 행을 먼저 끝낸다. 새 동의 시각은 옛 행의 종료 시각과 같다.
            Instant acceptedAt = locationConsentRepository.end(accountId, "REPLACED", now).orElse(now);
            locationConsentRepository.insert(accountId, CODE, version, acceptedAt);
        }
        return new LocationConsentResponse(ConsentDocumentResponse.from(document), true);
    }

    /** @throws ApiException 401 SESSION_UNAVAILABLE, 409 PROFILE_UNAVAILABLE */
    @Transactional
    public void withdraw(MemberPrincipal member) {
        lockMember(member);
        locationConsentRepository.end(member.accountId(), "WITHDRAWN", clock.instant());
    }

    private void lockMember(MemberPrincipal member) {
        memberLocks.lockAccount(member.accountId());
        memberPrincipalResolver.recheck(member);
    }

    private Optional<ConsentDocumentVersion> findDocument(Instant now) {
        return consentDocumentVersionRepository.findInEffectAt(now).stream()
                .filter(document -> CODE.equals(document.getConsentCode()))
                .findFirst();
    }

    private boolean hasConsented(UUID accountId, String version) {
        return locationConsentRepository.findActiveVersion(accountId).filter(version::equals).isPresent();
    }
}

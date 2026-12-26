package com.plasurf.api.infra.storage;

import java.time.Duration;
import java.util.Optional;

/**
 * 비공개 media 버킷의 공용 장소 사진을 서명 주소로 준다.
 * 주의: 요청마다 새로 서명하고 보관해 재사용하지 않는다. 재사용하면 남은 시간이 유효시간보다 짧아진다.
 */
class SignedPlacePhotoUrls implements PlacePhotoUrls {

    /** 근거: plasurf-docs design/data-lifecycle.md "열람과 서명 URL"(공용 장소 사진 5분) */
    private static final Duration EXPIRY = Duration.ofMinutes(5);

    private final HmacUrlSigner signer;

    SignedPlacePhotoUrls(HmacUrlSigner signer) {
        this.signer = signer;
    }

    @Override
    public Optional<String> urlOf(String storageKey) {
        return Optional.of(signer.signedGetUrl(storageKey, EXPIRY));
    }
}

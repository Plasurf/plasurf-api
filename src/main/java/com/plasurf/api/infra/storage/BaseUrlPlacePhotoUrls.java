package com.plasurf.api.infra.storage;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

/**
 * 설정한 기준 주소 뒤에 객체 키를 붙여 공용 장소 사진 URL을 만든다. 로컬과 테스트용이다.
 *
 * 기준 주소가 비어 있으면 주소를 만들지 않는다(응답의 photo가 null). 운영에는 운영 서명 구현이 들어올 때까지 값을 두지 않는다
 * (PR #53 리뷰, 2026-12-12 사용자 결정). 서명 유효시간은 미결정이다(plasurf-docs design/decisions.md "미디어와 장소 운영").
 * 주의: null은 엄밀히 "사진 없음"과 뜻이 다르다. 그래도 비공개 버킷이라(plasurf-docs infrastructure/deployment.md "객체 저장소")
 *       서명 없는 주소는 운영에서 열리지 않으므로, 깨진 주소를 주는 것보다 낫다고 판단했다.
 * 키의 '/'는 경로 구분으로 두고 나머지 경로에 쓸 수 없는 문자는 퍼센트 인코딩한다. 응답 스키마가 format: uri라 그대로 붙이지 않는다.
 */
@Component
public class BaseUrlPlacePhotoUrls implements PlacePhotoUrls {

    private static final Logger log = LoggerFactory.getLogger(BaseUrlPlacePhotoUrls.class);

    /** 비어 있으면 주소를 만들지 않는다 */
    private final Optional<String> baseUrl;

    /** @param baseUrl 설정 plasurf.place-photo-base-url. 없거나 공백이면 사진 주소를 만들지 않는다 */
    public BaseUrlPlacePhotoUrls(@Value("${plasurf.place-photo-base-url:}") String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            log.warn("plasurf.place-photo-base-url이 비어 있다. 공용 장소 사진은 응답에서 null이다.");
            this.baseUrl = Optional.empty();
        } else {
            this.baseUrl = Optional.of(requireBaseUrl(baseUrl));
        }
    }

    @Override
    public Optional<String> urlOf(String storageKey) {
        return baseUrl.map(base -> base + UriUtils.encodePath(storageKey, StandardCharsets.UTF_8));
    }

    /** 값을 적었는데 잘못된 경우는 깨진 URL을 응답하지 않고 시작할 때 실패한다. */
    private static String requireBaseUrl(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("plasurf.place-photo-base-url이 URI가 아니다");
        }
        boolean http = "http".equals(uri.getScheme()) || "https".equals(uri.getScheme());
        if (!http || uri.getHost() == null || uri.getRawQuery() != null || uri.getRawFragment() != null || !value.endsWith("/")) {
            throw new IllegalStateException("plasurf.place-photo-base-url은 http(s) 절대 주소이고 /로 끝나야 한다");
        }
        return value;
    }
}

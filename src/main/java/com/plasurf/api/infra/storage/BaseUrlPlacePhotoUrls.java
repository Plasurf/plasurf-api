package com.plasurf.api.infra.storage;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

/**
 * 설정한 기준 주소 뒤에 객체 키를 붙여 공용 장소 사진 URL을 만든다. 로컬과 테스트용이다.
 *
 * 주의: 서명하지 않는다. media 버킷은 비공개라(plasurf-docs infrastructure/deployment.md "객체 저장소") 운영에서는 이 URL로 파일이
 *       열리지 않는다. 운영 서명 구현은 버킷 연동 작업에서 만든다(PlacePhotoUrls).
 * 키의 '/'는 경로 구분으로 두고 나머지 경로에 쓸 수 없는 문자는 퍼센트 인코딩한다. 응답 스키마가 format: uri라 그대로 붙이지 않는다.
 */
@Component
public class BaseUrlPlacePhotoUrls implements PlacePhotoUrls {

    private final String baseUrl;

    public BaseUrlPlacePhotoUrls(@Value("${plasurf.place-photo-base-url}") String baseUrl) {
        this.baseUrl = requireBaseUrl(baseUrl);
    }

    @Override
    public String urlOf(String storageKey) {
        return baseUrl + UriUtils.encodePath(storageKey, StandardCharsets.UTF_8);
    }

    /** 잘못된 설정으로 깨진 URL을 응답하지 않고 시작할 때 실패한다. */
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

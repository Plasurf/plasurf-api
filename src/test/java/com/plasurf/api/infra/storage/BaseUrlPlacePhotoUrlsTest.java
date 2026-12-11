package com.plasurf.api.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/api/openapi/common.yaml PublicPhoto(url은 format: uri), 2026-12-12 총괄 결정(이슈 #52) */
@DisplayName("기준 주소로 만드는 공용 장소 사진 URL")
class BaseUrlPlacePhotoUrlsTest {

    @Test
    @DisplayName("기준 주소 뒤에 객체 키를 붙이고 '/'는 두며 경로에 못 쓰는 문자는 퍼센트 인코딩한다")
    void appendsEncodedKey() {
        PlacePhotoUrls urls = new BaseUrlPlacePhotoUrls("https://cdn.example.test/media/");

        String url = urls.urlOf("places/a b/사진#1.webp");

        assertThat(url).isEqualTo("https://cdn.example.test/media/places/a%20b/%EC%82%AC%EC%A7%84%231.webp");
        assertThat(URI.create(url).isAbsolute()).isTrue();
    }

    @Test
    @DisplayName("기준 주소가 http(s) 절대 주소가 아니거나 /로 끝나지 않거나 쿼리, 조각이 있으면 시작할 때 실패한다")
    void rejectsBadBaseUrl() {
        for (String base : List.of("", "/media/", "ftp://cdn.example.test/", "https://cdn.example.test/media",
                "https://cdn.example.test/?a=1/", "https://cdn.example.test/#x/", "https:///media/", "not a url/")) {
            assertThatThrownBy(() -> new BaseUrlPlacePhotoUrls(base)).as(base).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    @DisplayName("설정 기본값(연결되지 않는 .invalid 주소)은 받는다")
    void acceptsDefault() {
        assertThat(new BaseUrlPlacePhotoUrls("https://place-photos.invalid/").urlOf("k")).isEqualTo("https://place-photos.invalid/k");
    }
}

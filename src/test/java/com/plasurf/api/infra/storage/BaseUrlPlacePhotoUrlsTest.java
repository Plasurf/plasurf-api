package com.plasurf.api.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * 기준: plasurf-docs design/api/openapi/common.yaml PublicPhoto(url은 format: uri), 2026-12-12 총괄 결정(이슈 #52),
 *       PR #53 리뷰 사용자 결정(기준 주소가 비어 있으면 photo: null)
 */
@DisplayName("기준 주소로 만드는 공용 장소 사진 URL")
class BaseUrlPlacePhotoUrlsTest {

    @Test
    @DisplayName("기준 주소 뒤에 객체 키를 붙이고 '/'는 두며 경로에 못 쓰는 문자는 퍼센트 인코딩한다")
    void appendsEncodedKey() {
        PlacePhotoUrls urls = new BaseUrlPlacePhotoUrls("https://cdn.example.test/media/");

        String url = urls.urlOf("places/a b/사진#1.webp").orElseThrow();

        assertThat(url).isEqualTo("https://cdn.example.test/media/places/a%20b/%EC%82%AC%EC%A7%84%231.webp");
        assertThat(URI.create(url).isAbsolute()).isTrue();
    }

    @Test
    @DisplayName("기준 주소가 없거나 비어 있거나 공백이면 시작은 막지 않고 주소를 만들지 않는다")
    void noUrlWithoutBaseUrl() {
        for (String base : java.util.Arrays.asList(null, "", "  ")) {
            assertThat(new BaseUrlPlacePhotoUrls(base).urlOf("places/p1.webp")).as(String.valueOf(base)).isEmpty();
        }
    }

    /**
     * 고치기 전에는 환경 변수가 없으면 application-api.yml의 기본값 https://place-photos.invalid/로 주소를 만들었다
     * (2026-12-12 확인: https://place-photos.invalid/places/p1.webp). 운영에 값을 두지 않으면 주소가 나오지 않아야 한다.
     */
    @Test
    @DisplayName("application-api.yml은 환경 변수가 없으면 기준 주소가 비어 있어 주소를 만들지 않는다")
    void apiProfileHasNoDefault() throws Exception {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new YamlPropertySourceLoader().load("api", new ClassPathResource("application-api.yml")).getFirst());

        String base = env.getProperty("plasurf.place-photo-base-url");

        assertThat(base).isEmpty();
        assertThat(new BaseUrlPlacePhotoUrls(base).urlOf("places/p1.webp")).isEmpty();
    }

    @Test
    @DisplayName("값을 적었는데 http(s) 절대 주소가 아니거나 /로 끝나지 않거나 쿼리, 조각이 있으면 시작할 때 실패한다")
    void rejectsBadBaseUrl() {
        for (String base : List.of("/media/", "ftp://cdn.example.test/", "https://cdn.example.test/media",
                "https://cdn.example.test/?a=1/", "https://cdn.example.test/#x/", "https:///media/", "not a url/")) {
            assertThatThrownBy(() -> new BaseUrlPlacePhotoUrls(base)).as(base).isInstanceOf(IllegalStateException.class);
        }
    }
}

package com.plasurf.api.infra.storage;

import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 설정 상태로 공용 장소 사진 주소의 구현을 정한다. 키 ID와 비밀값이 있으면 서명 주소, 둘 다 없으면 기준 주소(로컬과 테스트).
 * 어중간한 설정은 사진이 조용히 null이 되거나 서명 없는 주소가 나가지 않게 시작할 때 실패한다(이슈 #131).
 * 오류 메시지에는 설정 이름만 적는다. 값은 비밀이다.
 */
@Configuration(proxyBeanMethods = false)
class PlacePhotoUrlsConfig {

    @Bean
    PlacePhotoUrls placePhotoUrls(
            @Value("${plasurf.storage.media-bucket:}") String mediaBucket,
            @Value("${plasurf.storage.hmac-access-id:}") String accessId,
            @Value("${plasurf.storage.hmac-secret:}") String secret,
            @Value("${plasurf.place-photo-base-url:}") String baseUrl,
            Clock clock) {
        // 비밀값을 파일에서 넣으면 끝에 줄바꿈이 붙을 수 있어 앞뒤 공백을 뗀다. 공백뿐이면 빈 값이다.
        String bucket = mediaBucket.strip();
        String id = accessId.strip();
        String key = secret.strip();
        if (id.isEmpty() && key.isEmpty()) {
            return new BaseUrlPlacePhotoUrls(baseUrl);
        }
        if (id.isEmpty()) {
            throw new IllegalStateException("plasurf.storage.hmac-access-id가 비어 있다. plasurf.storage.hmac-secret과 함께 설정한다");
        }
        if (key.isEmpty()) {
            throw new IllegalStateException("plasurf.storage.hmac-secret이 비어 있다. plasurf.storage.hmac-access-id와 함께 설정한다");
        }
        if (bucket.isEmpty()) {
            throw new IllegalStateException("plasurf.storage.media-bucket이 비어 있다. HMAC 키를 설정하면 버킷도 설정한다");
        }
        // gs://이름이나 이름/경로를 넣으면 앱은 시작하지만 서명 주소가 모두 없는 버킷을 가리킨다.
        if (bucket.contains("/") || bucket.contains(":")) {
            throw new IllegalStateException("plasurf.storage.media-bucket에는 버킷 이름만 넣는다. gs://나 경로는 붙이지 않는다");
        }
        if (!baseUrl.isBlank()) {
            throw new IllegalStateException(
                    "plasurf.place-photo-base-url은 서명 설정(plasurf.storage.media-bucket, hmac-access-id, hmac-secret)과 함께 쓸 수 없다");
        }
        return new SignedPlacePhotoUrls(new HmacUrlSigner(bucket, id, key, clock));
    }
}

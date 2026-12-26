package com.plasurf.api.infra.storage;

import java.time.Clock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * HMAC 키가 있으면 회원 이미지 주소를 서명하고, 없으면(로컬 기본) 만들지 않는다. 앱은 어느 쪽이든 시작한다(이슈 #134).
 * 키 ID와 비밀값 중 하나만 있는 설정과 media 버킷 이름은 PlacePhotoUrlsConfig가 시작할 때 거절한다.
 * 오류 메시지에는 설정 이름만 적는다. 값은 비밀이다.
 */
@Configuration(proxyBeanMethods = false)
class MemberImageUrlsConfig {

    @Bean
    MemberImageUrls memberImageUrls(
            @Value("${plasurf.storage.uploads-bucket:}") String uploadsBucket,
            @Value("${plasurf.storage.media-bucket:}") String mediaBucket,
            @Value("${plasurf.storage.hmac-access-id:}") String accessId,
            @Value("${plasurf.storage.hmac-secret:}") String secret,
            Clock clock) {
        // 앞뒤 공백을 떼는 이유는 PlacePhotoUrlsConfig와 같다.
        String uploads = uploadsBucket.strip();
        String id = accessId.strip();
        String key = secret.strip();
        if (id.isEmpty() || key.isEmpty()) {
            return new MemberImageUrls(null, null);
        }
        if (uploads.isEmpty()) {
            throw new IllegalStateException("plasurf.storage.uploads-bucket이 비어 있다. HMAC 키를 설정하면 버킷도 설정한다");
        }
        if (uploads.contains("/") || uploads.contains(":")) {
            throw new IllegalStateException("plasurf.storage.uploads-bucket에는 버킷 이름만 넣는다. gs://나 경로는 붙이지 않는다");
        }
        return new MemberImageUrls(new HmacUrlSigner(uploads, id, key, clock),
                new HmacUrlSigner(mediaBucket.strip(), id, key, clock));
    }
}

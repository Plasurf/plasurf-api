package com.plasurf.api.infra.storage;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Optional;

/**
 * 회원 이미지의 원본 업로드 주소(uploads 버킷)와 표시용 파일 열람 주소(media 버킷).
 * 근거: plasurf-docs design/api/README.md "이미지 업로드 공통 규약", design/data-lifecycle.md "열람과 서명 URL"
 *
 * 서명 설정이 없으면(MemberImageUrlsConfig) 두 메서드 모두 빈 값이다.
 * 주의: 반환하는 주소는 그 자체가 권한이라 로그에 남기지 않는다.
 */
public class MemberImageUrls {

    /** 근거: plasurf-docs design/data-lifecycle.md "이미지 업로드와 열람"(서명된 업로드 주소는 발급부터 10분) */
    private static final Duration UPLOAD_EXPIRY = Duration.ofMinutes(10);
    /** 근거: plasurf-docs design/api/places-and-records.md "변환한 이미지 미리보기", "파일 전송과 열람 순서"(최대 5분) */
    private static final Duration DOWNLOAD_EXPIRY = Duration.ofMinutes(5);
    /** 근거: plasurf-docs design/api/README.md "이미지 업로드 공통 규약"(1바이트부터 20MiB까지) */
    private static final String CONTENT_LENGTH_RANGE = "1,20971520";

    private final HmacUrlSigner uploads;
    private final HmacUrlSigner media;

    MemberImageUrls(HmacUrlSigner uploads, HmacUrlSigner media) {
        this.uploads = uploads;
        this.media = media;
    }

    /** @param headers 올릴 때 그대로 보낼 헤더. 서명에 들어간 값과 같다 */
    public record SignedUpload(String url, Map<String, String> headers, Instant expiresAt) {
    }

    public Optional<SignedUpload> upload(String objectKey, String contentType, Instant now) {
        if (uploads == null) {
            return Optional.empty();
        }
        // X-Goog-Date가 초 단위다. 자르지 않으면 저장하고 알려 주는 만료 시각이 서명의 만료보다 늦다.
        Instant issuedAt = now.truncatedTo(ChronoUnit.SECONDS);
        Map<String, String> headers = Map.of("Content-Type", contentType, "x-goog-content-length-range", CONTENT_LENGTH_RANGE);
        return Optional.of(new SignedUpload(uploads.signedPutUrl(objectKey, UPLOAD_EXPIRY, headers, issuedAt), headers,
                issuedAt.plus(UPLOAD_EXPIRY)));
    }

    /** 미리보기와 리뷰, 게시글, 프로필의 사진 열람이 같이 쓴다. 권한 확인은 부르는 쪽이 먼저 한다. */
    public Optional<String> download(String objectKey) {
        return Optional.ofNullable(media).map(signer -> signer.signedGetUrl(objectKey, DOWNLOAD_EXPIRY));
    }
}

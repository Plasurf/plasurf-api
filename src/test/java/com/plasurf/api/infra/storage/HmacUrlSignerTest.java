package com.plasurf.api.infra.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기준: plasurf-docs design/data-lifecycle.md "열람과 서명 URL", 구글 V4 서명 규격
 *       (https://docs.cloud.google.com/storage/docs/authentication/canonical-requests)
 *
 * 정규 요청의 기대값은 구글 정답 자료 signingV4Tests의 것이다(Apache-2.0,
 * https://github.com/googleapis/conformance-tests/blob/main/storage/v1/v4_signatures.json).
 * 정답 자료는 RSA 기준이라 알고리즘 이름만 HMAC으로 바꿔 비교한다. 자격 증명은 바꾸지 않고 자료의 서비스 계정 주소를
 * 접근 ID 자리에 그대로 넣는다(정규 요청에서 자격 증명은 인코딩해 넣는 문자열일 뿐이라 기대값을 고치지 않아도 된다).
 * 서명은 알고리즘이 달라 자료와 비교할 수 없어 openssl로 계산한 값과 비교한다.
 */
@DisplayName("HMAC 키 서명 주소")
class HmacUrlSignerTest {

    private static final String VECTOR_ACCESS_ID = "test-iam-credentials@dummy-project-id.iam.gserviceaccount.com";
    private static final String VECTOR_QUERY = "X-Goog-Algorithm=GOOG4-RSA-SHA256&X-Goog-Credential="
            + "test-iam-credentials%40dummy-project-id.iam.gserviceaccount.com%2F20190201%2Fauto%2Fstorage%2Fgoog4_request"
            + "&X-Goog-Date=20190201T090000Z&X-Goog-Expires=10&X-Goog-SignedHeaders=host";
    private static final String SECRET = "test-only-hmac-secret-000000000000";
    /** UTC로는 26일, 한국 시각으로는 27일이다. */
    private static final Instant AT = Instant.parse("2026-12-26T20:30:45Z");

    @Test
    @DisplayName("정답 자료 Simple GET, Vary bucket and object와 정규 요청이 같다")
    void matchesSimpleVectors() {
        assertThat(vectorRequest("test-bucket", "test-object")).isEqualTo(hmac("GET\n/test-bucket/test-object\n" + VECTOR_QUERY
                + "\nhost:storage.googleapis.com\n\nhost\nUNSIGNED-PAYLOAD"));
        assertThat(vectorRequest("test-bucket2", "test-object2")).isEqualTo(hmac("GET\n/test-bucket2/test-object2\n" + VECTOR_QUERY
                + "\nhost:storage.googleapis.com\n\nhost\nUNSIGNED-PAYLOAD"));
    }

    /**
     * 자료의 이 항목은 추가 헤더(header/name/with/slash)도 서명한다. 여기서는 host만 서명하므로(GET 주소) 기대값에서
     * 그 헤더만 뺀다. 이 항목으로 보려는 것은 객체 키의 '/'와 '&' 인코딩이다.
     */
    @Test
    @DisplayName("정답 자료 Slashes in object name should not be URL encoded와 경로가 같다")
    void keepsSlashes() {
        String vector = "GET\n/test-bucket/path/with/slashes/under_score/amper%26sand/file.ext\n"
                + VECTOR_QUERY.replace("SignedHeaders=host", "SignedHeaders=header%2Fname%2Fwith%2Fslash%3Bhost")
                + "\nheader/name/with/slash:should-be-encoded\nhost:storage.googleapis.com\n\n"
                + "header/name/with/slash;host\nUNSIGNED-PAYLOAD";
        String hostOnly = vector.replace("header/name/with/slash:should-be-encoded\n", "")
                .replace("header%2Fname%2Fwith%2Fslash%3Bhost", "host")
                .replace("header/name/with/slash;host", "host");

        assertThat(vectorRequest("test-bucket", "path/with/slashes/under_score/amper&sand/file.ext")).isEqualTo(hmac(hostOnly));
    }

    @Test
    @DisplayName("정답 자료 Forward Slashes should not be stripped와 정규 요청이 같다")
    void keepsLeadingSlash() {
        assertThat(vectorRequest("test-bucket", "/path/with/slashes/under_score/amper&sand/file.ext"))
                .isEqualTo(hmac("GET\n/test-bucket//path/with/slashes/under_score/amper%26sand/file.ext\n" + VECTOR_QUERY
                        + "\nhost:storage.googleapis.com\n\nhost\nUNSIGNED-PAYLOAD"));
    }

    /**
     * 기대 서명은 앱 코드 없이 계산했다(2026-12-26, OpenSSL 3.6.4).
     * <pre>
     * path='/test-bucket/places/%ED%95%9C%EA%B8%80%20a%2Bb%26c%27d%28e%29.webp'
     * query='X-Goog-Algorithm=GOOG4-HMAC-SHA256&X-Goog-Credential=test-only-access-id%2F20261226%2Fauto%2Fstorage%2Fgoog4_request&X-Goog-Date=20261226T203045Z&X-Goog-Expires=300&X-Goog-SignedHeaders=host'
     * hash=$(printf 'GET\n%s\n%s\nhost:storage.googleapis.com\n\nhost\nUNSIGNED-PAYLOAD' "$path" "$query" | openssl dgst -sha256 -r | cut -d' ' -f1)
     * mac() { printf '%s' "$2" | openssl dgst -sha256 -mac HMAC -macopt "$1" -r | cut -d' ' -f1; }
     * k=$(mac key:GOOG4test-only-hmac-secret-000000000000 20261226)
     * k=$(mac hexkey:$k auto); k=$(mac hexkey:$k storage); k=$(mac hexkey:$k goog4_request)
     * printf 'GOOG4-HMAC-SHA256\n20261226T203045Z\n20261226/auto/storage/goog4_request\n%s' "$hash" \
     *     | openssl dgst -sha256 -mac HMAC -macopt hexkey:$k -r
     * </pre>
     */
    @Test
    @DisplayName("한글, 공백, +, &, ', (가 든 키는 주소와 서명에 같은 인코딩을 쓰고, 날짜는 UTC다")
    void signsEncodedKeyWithUtcDate() {
        HmacUrlSigner signer = new HmacUrlSigner("test-bucket", "test-only-access-id", SECRET,
                Clock.fixed(AT, ZoneId.of("Asia/Seoul")));

        String url = signer.signedGetUrl("places/한글 a+b&c'd(e).webp", Duration.ofSeconds(300));

        assertThat(url).isEqualTo("https://storage.googleapis.com/test-bucket/places/%ED%95%9C%EA%B8%80%20a%2Bb%26c%27d%28e%29.webp"
                + "?X-Goog-Algorithm=GOOG4-HMAC-SHA256"
                + "&X-Goog-Credential=test-only-access-id%2F20261226%2Fauto%2Fstorage%2Fgoog4_request"
                + "&X-Goog-Date=20261226T203045Z&X-Goog-Expires=300&X-Goog-SignedHeaders=host"
                + "&X-Goog-Signature=82cbe8eba502a32bfb2dcf800a4f1829b512bbc33fb8ccf985c1dd85b64b2929");
    }

    @Test
    @DisplayName("정답 자료 Simple PUT과 정규 요청이 같다")
    void matchesSimplePutVector() {
        assertThat(vectorRequest("PUT", Map.of())).isEqualTo(hmac("PUT\n/test-bucket/test-object\n" + VECTOR_QUERY
                + "\nhost:storage.googleapis.com\n\nhost\nUNSIGNED-PAYLOAD"));
    }

    /** 헤더 이름은 소문자로 바꿔 host와 함께 순서대로 적고, SignedHeaders의 ';'는 %3B다. */
    @Test
    @DisplayName("정답 자료 Simple headers와 정규 요청이 같다")
    void matchesSignedHeadersVector() {
        assertThat(vectorRequest("GET", Map.of("foo", "foo-value", "BAR", "BAR-value")))
                .isEqualTo(hmac("GET\n/test-bucket/test-object\n"
                        + VECTOR_QUERY.replace("SignedHeaders=host", "SignedHeaders=bar%3Bfoo%3Bhost")
                        + "\nbar:BAR-value\nfoo:foo-value\nhost:storage.googleapis.com\n\nbar;foo;host\nUNSIGNED-PAYLOAD"));
    }

    /**
     * 기대 서명은 앱 코드 없이 계산했다(2026-12-26, OpenSSL 3.6.4, bash).
     * <pre>
     * p='/test-uploads/members/0197a000-0000-7000-8000-000000000001'
     * query='X-Goog-Algorithm=GOOG4-HMAC-SHA256&X-Goog-Credential=test-only-access-id%2F20261226%2Fauto%2Fstorage%2Fgoog4_request&X-Goog-Date=20261226T203045Z&X-Goog-Expires=600&X-Goog-SignedHeaders=content-type%3Bhost%3Bx-goog-content-length-range'
     * hash=$(printf 'PUT\n%s\n%s\ncontent-type:image/jpeg\nhost:storage.googleapis.com\nx-goog-content-length-range:1,20971520\n\ncontent-type;host;x-goog-content-length-range\nUNSIGNED-PAYLOAD' "$p" "$query" | openssl dgst -sha256 -r | cut -d' ' -f1)
     * mac() { printf '%s' "$2" | openssl dgst -sha256 -mac HMAC -macopt "$1" -r | cut -d' ' -f1; }
     * k=$(mac key:GOOG4test-only-hmac-secret-000000000000 20261226)
     * k=$(mac hexkey:$k auto); k=$(mac hexkey:$k storage); k=$(mac hexkey:$k goog4_request)
     * printf 'GOOG4-HMAC-SHA256\n20261226T203045Z\n20261226/auto/storage/goog4_request\n%s' "$hash" \
     *     | openssl dgst -sha256 -mac HMAC -macopt hexkey:$k -r
     * </pre>
     */
    @Test
    @DisplayName("업로드 주소는 받은 발급 시각과 헤더를 서명한다")
    void signsPutWithHeaders() {
        HmacUrlSigner signer = new HmacUrlSigner("test-uploads", "test-only-access-id", SECRET, Clock.systemUTC());

        String url = signer.signedPutUrl("members/0197a000-0000-7000-8000-000000000001", Duration.ofSeconds(600),
                Map.of("Content-Type", "image/jpeg", "x-goog-content-length-range", "1,20971520"), AT);

        assertThat(url).isEqualTo("https://storage.googleapis.com/test-uploads/members/0197a000-0000-7000-8000-000000000001"
                + "?X-Goog-Algorithm=GOOG4-HMAC-SHA256"
                + "&X-Goog-Credential=test-only-access-id%2F20261226%2Fauto%2Fstorage%2Fgoog4_request"
                + "&X-Goog-Date=20261226T203045Z&X-Goog-Expires=600"
                + "&X-Goog-SignedHeaders=content-type%3Bhost%3Bx-goog-content-length-range"
                + "&X-Goog-Signature=920eac0b01583e8f96905d965ba4979bc464bccb7187045af7eee199155bb50b");
    }

    @Test
    @DisplayName("장소 사진 구현의 유효시간은 300초다")
    void placePhotoExpiresInFiveMinutes() {
        PlacePhotoUrls urls = new SignedPlacePhotoUrls(new HmacUrlSigner("b", "id", SECRET, Clock.fixed(AT, ZoneOffset.UTC)));

        assertThat(urls.urlOf("places/p1.webp").orElseThrow()).contains("&X-Goog-Expires=300&");
    }

    @Test
    @DisplayName("toString에 비밀값이 없다")
    void toStringHidesSecret() {
        HmacUrlSigner signer = new HmacUrlSigner("b", "id", SECRET, Clock.systemUTC());

        assertThat(signer.toString()).doesNotContain(SECRET);
        assertThat(new SignedPlacePhotoUrls(signer).toString()).doesNotContain(SECRET);
    }

    private static String vectorRequest(String bucket, String key) {
        Clock clock = Clock.fixed(Instant.parse("2019-02-01T09:00:00Z"), ZoneOffset.UTC);
        return new HmacUrlSigner(bucket, VECTOR_ACCESS_ID, SECRET, clock).canonicalRequest(key, Duration.ofSeconds(10));
    }

    private static String vectorRequest(String method, Map<String, String> headers) {
        return new HmacUrlSigner("test-bucket", VECTOR_ACCESS_ID, SECRET, Clock.systemUTC()).canonicalRequest(method, "test-object",
                Duration.ofSeconds(10), headers, Instant.parse("2019-02-01T09:00:00Z"));
    }

    private static String hmac(String vectorRequest) {
        return vectorRequest.replace("GOOG4-RSA-SHA256", "GOOG4-HMAC-SHA256");
    }
}

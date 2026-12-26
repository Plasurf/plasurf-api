package com.plasurf.api.infra.storage;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.web.util.UriUtils;

/**
 * Cloud Storage 객체를 읽고(GET) 올리는(PUT) V4 서명 주소를 HMAC 키로 만든다(GOOG4-HMAC-SHA256).
 * 규격: https://docs.cloud.google.com/storage/docs/authentication/canonical-requests 와 같은 곳의 signatures
 *
 * signBlob 대신 HMAC 키를 쓰는 이유: 서버 안에서 계산해 외부 호출이 없다. 지도 응답 하나에 주소를 200개까지 만들고
 * 목록은 DB 트랜잭션 안에서 만들어, 호출을 하면 그동안 DB 연결도 잡는다(이슈 #131).
 */
final class HmacUrlSigner {

    private static final String HOST = "storage.googleapis.com";
    private static final String SIGNING_ALGORITHM = "GOOG4-HMAC-SHA256";
    private static final String MAC_ALGORITHM = "HmacSHA256";
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final String SCOPE_SUFFIX = "/auto/storage/goog4_request";

    private final String bucket;
    private final String accessId;
    private final String secret;
    private final Clock clock;

    HmacUrlSigner(String bucket, String accessId, String secret, Clock clock) {
        this.bucket = bucket;
        this.accessId = accessId;
        this.secret = secret;
        this.clock = clock;
    }

    /**
     * @param expiry 발급부터 주소가 열리는 시간
     * @return 헤더 없이 GET으로 여는 절대 주소
     */
    String signedGetUrl(String objectKey, Duration expiry) {
        return signedUrl("GET", objectKey, expiry, Map.of(), clock.instant());
    }

    /**
     * @param headers 올리는 쪽이 같은 값으로 보내야 하는 헤더. host는 넣지 않는다
     * @param issuedAt 만료 시각을 따로 저장하는 쪽과 같은 시각을 쓰도록 받는다
     */
    String signedPutUrl(String objectKey, Duration expiry, Map<String, String> headers, Instant issuedAt) {
        return signedUrl("PUT", objectKey, expiry, headers, issuedAt);
    }

    /** 서명의 대상이 되는 정규 요청. 구글 정답 자료와 비교하려고 따로 연다. */
    String canonicalRequest(String objectKey, Duration expiry) {
        return canonicalRequest("GET", objectKey, expiry, Map.of(), clock.instant());
    }

    String canonicalRequest(String method, String objectKey, Duration expiry, Map<String, String> headers, Instant issuedAt) {
        SortedMap<String, String> signed = signedHeaders(headers);
        return canonicalRequest(method, path(objectKey), query(TIMESTAMP.format(issuedAt), expiry, signed), signed);
    }

    private String signedUrl(String method, String objectKey, Duration expiry, Map<String, String> headers, Instant issuedAt) {
        String timestamp = TIMESTAMP.format(issuedAt);
        SortedMap<String, String> signed = signedHeaders(headers);
        String path = path(objectKey);
        String query = query(timestamp, expiry, signed);
        return "https://" + HOST + path + "?" + query
                + "&X-Goog-Signature=" + signature(timestamp, canonicalRequest(method, path, query, signed));
    }

    /** 규격은 헤더 이름을 소문자로 바꿔 이름 순서로 적으라고 한다. */
    private static SortedMap<String, String> signedHeaders(Map<String, String> headers) {
        SortedMap<String, String> signed = new TreeMap<>();
        headers.forEach((name, value) -> signed.put(name.toLowerCase(Locale.ROOT), value));
        signed.put("host", HOST);
        return signed;
    }

    private static String canonicalRequest(String method, String path, String query, SortedMap<String, String> headers) {
        String lines = headers.entrySet().stream().map(h -> h.getKey() + ":" + h.getValue() + "\n").collect(Collectors.joining());
        return method + "\n" + path + "\n" + query + "\n" + lines + "\n" + String.join(";", headers.keySet()) + "\nUNSIGNED-PAYLOAD";
    }

    /**
     * 주소와 서명이 같은 값을 쓴다. UriUtils.encodePath는 +, &, ', ( 등을 그대로 두는데 규격은 인코딩하라고 해서
     * '/'로 나눈 조각마다 encode를 쓴다. 빈 조각("a//b", 앞의 '/')도 객체 키의 일부라 남긴다.
     */
    private String path(String objectKey) {
        String key = Arrays.stream(objectKey.split("/", -1)).map(HmacUrlSigner::encode).collect(Collectors.joining("/"));
        return "/" + encode(bucket) + "/" + key;
    }

    /** 규격대로 이름 순서로 적는다. */
    private String query(String timestamp, Duration expiry, SortedMap<String, String> headers) {
        return "X-Goog-Algorithm=" + SIGNING_ALGORITHM
                + "&X-Goog-Credential=" + encode(accessId + "/" + date(timestamp) + SCOPE_SUFFIX)
                + "&X-Goog-Date=" + timestamp
                + "&X-Goog-Expires=" + expiry.toSeconds()
                + "&X-Goog-SignedHeaders=" + encode(String.join(";", headers.keySet()));
    }

    private String signature(String timestamp, String canonicalRequest) {
        try {
            String requestHash = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(canonicalRequest.getBytes(StandardCharsets.UTF_8)));
            String stringToSign = SIGNING_ALGORITHM + "\n" + timestamp + "\n" + date(timestamp) + SCOPE_SUFFIX + "\n" + requestHash;
            byte[] key = hmac(("GOOG4" + secret).getBytes(StandardCharsets.UTF_8), date(timestamp));
            key = hmac(key, "auto");
            key = hmac(key, "storage");
            key = hmac(key, "goog4_request");
            return HexFormat.of().formatHex(hmac(key, stringToSign));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256과 HmacSHA256은 모든 JDK가 제공해야 한다", e);
        }
    }

    private static byte[] hmac(byte[] key, String value) throws GeneralSecurityException {
        // Mac은 스레드 안전하지 않아 매번 만든다.
        Mac mac = Mac.getInstance(MAC_ALGORITHM);
        mac.init(new SecretKeySpec(key, MAC_ALGORITHM));
        return mac.doFinal(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String date(String timestamp) {
        return timestamp.substring(0, 8);
    }

    private static String encode(String value) {
        return UriUtils.encode(value, StandardCharsets.UTF_8);
    }
}

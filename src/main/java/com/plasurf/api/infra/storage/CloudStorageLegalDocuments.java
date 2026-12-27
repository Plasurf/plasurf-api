package com.plasurf.api.infra.storage;

import com.plasurf.api.infra.storage.LegalDocuments.Result.Found;
import com.plasurf.api.infra.storage.LegalDocuments.Result.Missing;
import com.plasurf.api.infra.storage.LegalDocuments.Result.TooLarge;
import com.plasurf.api.infra.storage.LegalDocuments.Result.Unavailable;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;

/**
 * Cloud Storage JSON API의 alt=media GET으로 legal 버킷을 읽는다.
 *
 * 공식 클라이언트(google-cloud-storage) 대신 HTTP로 직접 읽는 이유는 build.gradle의 의존성 주석에 있다.
 * 앱에서 다시 시도하지 않고(JDK HttpClient의 연결 재시도는 전체 제한 시간 안에서만 일어난다) 원문을 보관하지도 않는다. 응답이 공개 캐시라(design/api/authentication.md "동의 문서 원문 조회") 그것으로 충분한지 먼저 본다.
 */
@Component
public class CloudStorageLegalDocuments implements LegalDocuments {

    /** 실제 Cloud Storage 주소. 토큰은 이 주소로만 보낸다. */
    static final String DEFAULT_BASE_URL = "https://storage.googleapis.com";

    /**
     * 파일 하나의 최대 크기. 근거: plasurf-docs infrastructure/deployment.md "객체 저장소".
     * 이유: 공개 경로라 누구나 동시에 부른다. 큰 파일이 잘못 등록되면 해시를 확인하기도 전에 메모리를 다 써 다른 API까지 멈춘다.
     */
    static final int MAX_BYTES = 1024 * 1024;

    /** 토큰 발급부터 본문을 다 받을 때까지의 상한. 설정으로 줄일 수만 있다. 근거: plasurf-docs infrastructure/deployment.md "객체 저장소" */
    static final Duration MAX_TIMEOUT = Duration.ofSeconds(5);

    /**
     * 한 인스턴스에서 동시에 읽는 수. 넘으면 기다리지 않고 읽지 못함으로 답한다.
     * 이유: 요청 스레드는 읽기가 끝날 때까지 기다린다. 제한이 없으면 저장소가 멈췄을 때 이 공개 경로가 요청 스레드를 모두 차지해 로그인까지 멈춘다
     *       (PR #101 리뷰).
     * 값: 문서에 없어 정했다(2026-12-23). Tomcat 기본 요청 스레드 200개의 10%다. 원문 메모리도 20 MiB 안팎에 머문다. 운영 지표를 보고 조정한다.
     */
    static final int MAX_CONCURRENT = 20;

    private static final Logger log = LoggerFactory.getLogger(CloudStorageLegalDocuments.class);

    private final String baseUrl;
    /** 비어 있으면 늘 읽지 못함으로 답한다 */
    private final String bucket;
    private final Duration timeout;
    private final HttpClient http;
    private final StorageAccessToken accessToken;
    private final Semaphore permits = new Semaphore(MAX_CONCURRENT);

    /**
     * @param baseUrl 비어 있으면 실제 Cloud Storage. 다른 값은 로컬과 테스트의 가짜 저장소용이다
     * @param timeout 토큰 발급과 본문 받기까지 합친 전체 시간. 근거: plasurf-docs infrastructure/deployment.md "객체 저장소"(5초)
     */
    @Autowired
    public CloudStorageLegalDocuments(
            @Value("${plasurf.storage.base-url:}") String baseUrl,
            @Value("${plasurf.storage.legal-bucket:}") String bucket,
            @Value("${plasurf.storage.read-timeout:5s}") Duration timeout) {
        // HTTP/1.1로 고정한다. HTTP/2는 연결 하나를 같이 써서, 응답 없이 끊긴 연결이 남으면 뒤 요청도 시간 초과가 된다.
        // 리다이렉트는 따라가지 않는다(기본값). 토큰이 다른 주소로 가지 않게 하려는 것이다.
        this(baseUrl, bucket, timeout, HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
                new StorageAccessToken.ApplicationDefault(StorageAccessToken.READ_ONLY));
    }

    CloudStorageLegalDocuments(String baseUrl, String bucket, Duration timeout, HttpClient http, StorageAccessToken accessToken) {
        this.baseUrl = baseUrl.isBlank() ? DEFAULT_BASE_URL : requireOrigin(baseUrl);
        this.bucket = bucket.strip();
        this.timeout = requireTimeout(timeout);
        this.http = http;
        this.accessToken = accessToken;
        if (this.bucket.isEmpty()) {
            log.warn("plasurf.storage.legal-bucket이 비어 있다. 동의 문서 원문 조회는 503이다.");
        }
    }

    /**
     * 요청 전체를 따로 띄우고 제한 시간까지만 기다린다. 이유: HttpRequest.timeout은 응답 헤더까지만 재고, 토큰 발급은 라이브러리가 따로 호출해서
     * 단계마다 제한을 두면 합이 늘어난다. 시간이 지나면 인터럽트로 소켓을 닫는다.
     */
    @Override
    public Result read(String key) {
        if (bucket.isEmpty()) {
            return new Unavailable("BUCKET_NOT_CONFIGURED");
        }
        if (!permits.tryAcquire()) {
            return new Unavailable("TOO_MANY_READS");
        }
        try {
            return readWithinTimeout(key);
        } finally {
            permits.release();
        }
    }

    private Result readWithinTimeout(String key) {
        FutureTask<Result> task = new FutureTask<>(() -> fetch(key));
        Thread.ofVirtual().name("legal-document-read").start(task);
        try {
            return task.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            return new Unavailable("TIMEOUT");
        } catch (ExecutionException e) {
            // 예외 메시지에는 주소나 응답 내용이 들어 있을 수 있어 종류만 넘긴다.
            return new Unavailable(e.getCause().getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            task.cancel(true);
            return new Unavailable("INTERRUPTED");
        }
    }

    private Result fetch(String key) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(objectUri(key)).GET();
        if (baseUrl.equals(DEFAULT_BASE_URL)) {
            String token;
            try {
                token = accessToken.get();
            } catch (IOException | RuntimeException e) {
                return new Unavailable("TOKEN_" + e.getClass().getSimpleName());
            }
            request.header("Authorization", "Bearer " + token);
        }
        HttpResponse<InputStream> response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        // 본문을 다 읽지 않고 닫으면 연결이 끊긴다. 오류 본문과 상한을 넘는 나머지는 받지 않는다.
        try (InputStream body = response.body()) {
            return switch (response.statusCode()) {
                case 200 -> readLimited(body);
                case 404 -> new Missing();
                default -> new Unavailable("HTTP_" + response.statusCode());
            };
        }
    }

    /** 상한보다 한 바이트 더 읽어 넘는지 본다. Content-Length는 없거나 틀릴 수 있어 믿지 않는다. */
    private static Result readLimited(InputStream body) throws IOException {
        byte[] content = body.readNBytes(MAX_BYTES + 1);
        return content.length > MAX_BYTES ? new TooLarge() : new Found(content);
    }

    /**
     * 키를 경로 한 칸으로 인코딩한다('/'는 %2F).
     * 주의: 실제 Cloud Storage는 '/'를 그대로 보내면 404다. 가짜 저장소(fake-gcs-server)는 200을 줘서 이 실수를 잡지 못한다(2026-12-23 확인).
     */
    private URI objectUri(String key) {
        return URI.create(baseUrl + "/storage/v1/b/" + UriUtils.encode(bucket, StandardCharsets.UTF_8)
                + "/o/" + UriUtils.encode(key, StandardCharsets.UTF_8) + "?alt=media");
    }

    private static Duration requireTimeout(Duration value) {
        if (value.toMillis() <= 0 || value.compareTo(MAX_TIMEOUT) > 0) {
            throw new IllegalStateException("plasurf.storage.read-timeout은 1ms 이상 5s 이하여야 한다");
        }
        return value;
    }

    /** 값을 적었는데 잘못된 경우는 요청마다 503을 내지 않고 시작할 때 실패한다. */
    static String requireOrigin(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("plasurf.storage.base-url이 URI가 아니다");
        }
        boolean http = "http".equals(uri.getScheme()) || "https".equals(uri.getScheme());
        if (!http || uri.getHost() == null || !value.equals(uri.getScheme() + "://" + uri.getRawAuthority()) || uri.getRawUserInfo() != null) {
            throw new IllegalStateException("plasurf.storage.base-url은 스킴://호스트[:포트]만 적는다(끝에 /를 붙이지 않는다)");
        }
        return value;
    }
}

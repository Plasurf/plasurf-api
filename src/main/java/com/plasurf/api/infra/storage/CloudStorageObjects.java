package com.plasurf.api.infra.storage;

import com.google.auth.Retryable;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.util.UriUtils;
import tools.jackson.databind.json.JsonMapper;

/**
 * Cloud Storage JSON API로 이미지 객체를 받고, 없을 때만 만들거나 복사하고, 메타데이터를 읽는다. 앱에서 다시 시도하지 않는다.
 * 근거: plasurf-docs infrastructure/deployment.md "객체 저장소"
 *
 * 컴포넌트 표시를 붙이지 않는다. 쓰기 권한 토큰을 받는 클래스라 이미지 처리기만 {@code @Import}로 싣는다(MediaProcessorBeans).
 * 회원 API에서는 CloudStorageEvidencePhotos가 안에 감춰 쓴다. 서비스가 받는 빈은 증빙 복사만 하는 EvidencePhotos다.
 *
 * 모든 메서드는 토큰 발급부터 본문을 다 받을 때까지를 deadline(System.nanoTime() 기준)에 끊는다.
 */
public class CloudStorageObjects {

    /** 메타데이터 응답에서 읽는 상한. 객체의 사용자 메타데이터는 8 KiB까지다. */
    private static final int MAX_METADATA_BYTES = 64 * 1024;

    /** 받지 못했거나 저장하지 못했다. 다시 하면 될 수 있다. */
    public static class StorageException extends RuntimeException {

        private final String reason;
        private final boolean needsAttention;

        StorageException(String reason, boolean needsAttention) {
            super(reason, null, false, false);
            this.reason = reason;
            this.needsAttention = needsAttention;
        }

        /** 상태 코드나 예외 종류. 주소, 객체 이름, 응답 본문은 담지 않아 로그에 남길 수 있다. */
        public String reason() {
            return reason;
        }

        /** 기다려서 낫는 실패가 아니다(권한, 설정, 예상하지 못한 응답). */
        public boolean needsAttention() {
            return needsAttention;
        }
    }

    /** @param metadata 객체를 만들 때 적은 사용자 메타데이터 */
    public record ObjectInfo(long size, Map<String, String> metadata) {
    }

    /** @param rewriteToken 복사가 끝났으면 null */
    private record Rewrite(String generation, String rewriteToken) {
    }

    private interface Reader<T> {
        T read(int status, InputStream body) throws IOException;
    }

    private final String baseUrl;
    private final JsonMapper json;
    private final HttpClient http;
    private final StorageAccessToken accessToken;

    /** @param baseUrl 비어 있으면 실제 Cloud Storage다. 토큰은 그 주소로만 보낸다 */
    @Autowired
    public CloudStorageObjects(@Value("${plasurf.storage.base-url:}") String baseUrl, JsonMapper json) {
        // HTTP/1.1로 고정하고 리다이렉트를 따라가지 않는다(기본값). 이유는 CloudStorageLegalDocuments와 같다.
        this(baseUrl, json, HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(),
                new StorageAccessToken.ApplicationDefault(StorageAccessToken.READ_WRITE));
    }

    CloudStorageObjects(String baseUrl, JsonMapper json, HttpClient http, StorageAccessToken accessToken) {
        this.baseUrl = baseUrl.isBlank() ? CloudStorageLegalDocuments.DEFAULT_BASE_URL : CloudStorageLegalDocuments.requireOrigin(baseUrl);
        this.json = json;
        this.http = http;
        this.accessToken = accessToken;
    }

    /**
     * 그 버전의 객체를 앞에서부터 maxBytes까지만 읽는다. Content-Length는 없거나 틀릴 수 있어 믿지 않는다.
     * 잘렸는지는 알려 주지 않는다. 상한을 넘는지 봐야 하면 1바이트 더 크게 부르고 길이를 본다.
     *
     * @return 그 버전이 없으면 빈 값
     * @throws StorageException 받지 못했다
     */
    public Optional<byte[]> download(String bucket, String key, String generation, int maxBytes, long deadline) {
        URI uri = URI.create(objectUri(bucket, key) + "?alt=media&generation=" + encode(generation));
        return send(HttpRequest.newBuilder(uri).GET(), deadline, (status, body) -> switch (status) {
            case 200 -> Optional.of(body.readNBytes(maxBytes));
            case 404 -> Optional.empty();
            default -> throw failed(status);
        });
    }

    /**
     * 같은 키의 객체가 없을 때만 만든다(ifGenerationMatch=0).
     *
     * @return 이미 있어서 만들지 않았으면 false
     * @throws StorageException 만들었는지 알 수 없는 경우를 포함해 실패했다
     */
    public boolean create(String bucket, String key, byte[] content, String contentType, String cacheControl,
            Map<String, String> metadata, long deadline) {
        String boundary = "plasurf-" + UUID.randomUUID();
        String head = "--" + boundary + "\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n"
                + json.writeValueAsString(Map.of("name", key, "contentType", contentType, "cacheControl", cacheControl,
                        "metadata", metadata))
                + "\r\n--" + boundary + "\r\nContent-Type: " + contentType + "\r\n\r\n";
        URI uri = URI.create(baseUrl + "/upload/storage/v1/b/" + encode(bucket) + "/o?uploadType=multipart&ifGenerationMatch=0");
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .header("Content-Type", "multipart/related; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArrays(List.of(head.getBytes(StandardCharsets.UTF_8), content,
                        ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII))));
        return send(request, deadline, (status, body) -> switch (status) {
            case 200 -> true;
            case 412 -> false;
            default -> throw failed(status);
        });
    }

    /**
     * 저장소 안에서 복사한다. 앱은 내용을 받지 않는다. 같은 키의 객체가 없을 때만 만든다(ifGenerationMatch=0).
     * 메타데이터를 본문으로 보내면 원본의 것 대신 그 값만 붙는다. 비워 보내면 원본의 사용자 메타데이터까지 따라온다.
     * copy 대신 rewrite를 쓰는 이유: copy는 rewrite를 한 번만 불러, 한 번에 끝나지 않는 객체에서 실패한다. rewrite는 끝날 때까지
     * 토큰으로 이어서 부른다(버킷의 위치나 저장 등급이 다르면 나뉠 수 있다).
     * 근거: https://docs.cloud.google.com/storage/docs/json_api/v1/objects/rewrite (2026-12-27 확인)
     *
     * @return 만든 객체의 generation
     * @throws StorageException 실패했다. 시간 초과나 끊긴 연결이면 객체가 만들어졌을 수 있다
     */
    public String copy(String sourceBucket, String sourceKey, String bucket, String key, String contentType, String cacheControl,
            long deadline) {
        String uri = objectUri(sourceBucket, sourceKey) + "/rewriteTo/b/" + encode(bucket) + "/o/" + encode(key) + "?ifGenerationMatch=0";
        String metadata = json.writeValueAsString(Map.of("contentType", contentType, "cacheControl", cacheControl));
        String token = null;
        while (true) {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(token == null ? uri : uri + "&rewriteToken=" + encode(token)))
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(metadata));
            Rewrite result = send(request, deadline, (status, body) -> {
                if (status != 200) {
                    throw failed(status);
                }
                return rewrite(body.readNBytes(MAX_METADATA_BYTES));
            });
            if (result.rewriteToken() == null) {
                return result.generation();
            }
            token = result.rewriteToken();
        }
    }

    private Rewrite rewrite(byte[] response) {
        var result = json.readTree(response);
        boolean done = result.path("done").asBoolean(false);
        String value = (done ? result.path("resource").path("generation") : result.path("rewriteToken")).asString("");
        if (value.isEmpty()) {
            throw new StorageException("UNEXPECTED_RESPONSE", true);
        }
        return done ? new Rewrite(value, null) : new Rewrite(null, value);
    }

    /**
     * @return 객체가 없으면 빈 값
     * @throws StorageException 읽지 못했다
     */
    public Optional<ObjectInfo> stat(String bucket, String key, long deadline) {
        return send(HttpRequest.newBuilder(URI.create(objectUri(bucket, key))).GET(), deadline, (status, body) -> switch (status) {
            case 200 -> Optional.of(info(body.readNBytes(MAX_METADATA_BYTES)));
            case 404 -> Optional.empty();
            default -> throw failed(status);
        });
    }

    private ObjectInfo info(byte[] response) {
        var object = json.readTree(response);
        Map<String, String> metadata = new HashMap<>();
        object.path("metadata").properties().forEach(entry -> metadata.put(entry.getKey(), entry.getValue().asString("")));
        // JSON API는 int64를 문자열로 준다.
        return new ObjectInfo(Long.parseLong(object.path("size").asString("")), metadata);
    }

    private static StorageException failed(int status) {
        return new StorageException("HTTP_" + status, status != 429 && status < 500);
    }

    /**
     * 요청 전체를 따로 띄우고 deadline까지만 기다린다. 시간이 지나면 인터럽트로 소켓을 닫는다(CloudStorageLegalDocuments와 같은 이유).
     * 주의: 토큰 발급 중의 인터럽트는 라이브러리의 연결을 끊지 못할 수 있다. 그래도 시한에 돌아오고, 뒤늦게 토큰을 받아도 요청을 보내지 않는다.
     */
    private <T> T send(HttpRequest.Builder request, long deadline, Reader<T> reader) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new StorageException("TIMEOUT", false);
        }
        FutureTask<T> task = new FutureTask<>(() -> exchange(request, reader));
        Thread.ofVirtual().name("storage-object").start(task);
        try {
            return task.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            throw new StorageException("TIMEOUT", false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            task.cancel(true);
            throw new StorageException("INTERRUPTED", false);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof StorageException failure) {
                throw failure;
            }
            // 예외 메시지에는 주소나 응답 내용이 들어 있을 수 있어 종류만 넘긴다.
            Throwable cause = e.getCause();
            throw new StorageException(cause.getClass().getSimpleName(), !(cause instanceof IOException));
        }
    }

    private <T> T exchange(HttpRequest.Builder request, Reader<T> reader) throws IOException, InterruptedException {
        if (baseUrl.equals(CloudStorageLegalDocuments.DEFAULT_BASE_URL)) {
            String token;
            try {
                token = accessToken.get();
            } catch (IOException | RuntimeException e) {
                throw new StorageException("TOKEN_" + e.getClass().getSimpleName(), !temporary(e));
            }
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            request.header("Authorization", "Bearer " + token);
        }
        HttpResponse<InputStream> response = http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        // 본문을 다 읽지 않고 닫으면 연결이 끊긴다. 오류 본문과 상한을 넘는 나머지는 받지 않는다.
        try (InputStream body = response.body()) {
            return reader.read(response.statusCode(), body);
        }
    }

    /**
     * 토큰을 받다가 잠깐 끊긴 것인가. 자격 증명을 찾지 못한 것도 IOException이라, 끊긴 것이 분명한 종류만 고른다.
     * Retryable은 메타데이터 서버의 5xx처럼 라이브러리가 다시 해도 된다고 본 실패다.
     */
    private static boolean temporary(Exception e) {
        return e instanceof SocketTimeoutException || e instanceof SocketException
                || e instanceof Retryable failure && failure.isRetryable();
    }

    /** 키는 경로 한 칸이다('/'는 %2F). 실제 저장소는 '/'를 그대로 보내면 404다. */
    private String objectUri(String bucket, String key) {
        return baseUrl + "/storage/v1/b/" + encode(bucket) + "/o/" + encode(key);
    }

    private static String encode(String value) {
        return UriUtils.encode(value, StandardCharsets.UTF_8);
    }
}

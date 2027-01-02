package com.plasurf.api.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.common.web.RequestIdFilter;
import com.plasurf.api.support.LogCheck;
import com.plasurf.api.support.PostgresTestDatabase;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 실제 서버를 띄워 필터, 컨트롤러, 오류 처리기를 모두 거친 응답을 확인한다.
 * 기준: plasurf-docs design/api/README.md "오류와 재시도", openapi/common.yaml "Error"
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
// 테스트 클래스 안의 클래스는 자동 등록되지 않아서 직접 넣는다.
@Import({ErrorResponseTest.ErrorTestController.class, PostgresTestDatabase.class})
@ExtendWith(OutputCaptureExtension.class)
@DisplayName("공통 오류 응답과 요청 ID")
class ErrorResponseTest {

    @Value("${local.server.port}")
    int port;

    private final HttpClient http = HttpClient.newHttpClient();
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    @DisplayName("없는 주소는 404 NOT_FOUND를 공통 형식으로 응답한다")
    void notFoundForUnknownPath() throws Exception {
        HttpResponse<String> res = send(get("/no-such-path"));

        assertThat(res.statusCode()).isEqualTo(404);
        assertErrorBody(res, "NOT_FOUND");
    }

    @Test
    @DisplayName("성공 응답에도 요청 ID 헤더가 붙는다")
    void requestIdOnSuccess() throws Exception {
        HttpResponse<String> res = send(get("/test/errors/ok"));

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(res.headers().firstValue(RequestIdFilter.HEADER)).hasValueSatisfying(id -> assertThat(id).startsWith("req_"));
    }

    @Test
    @DisplayName("클라이언트가 보낸 요청 ID는 쓰지 않는다")
    void ignoresClientRequestId() throws Exception {
        HttpResponse<String> res = send(get("/test/errors/ok").header(RequestIdFilter.HEADER, "client-sent-id"));

        assertThat(res.headers().firstValue(RequestIdFilter.HEADER)).hasValueSatisfying(id ->
                assertThat(id).startsWith("req_").isNotEqualTo("client-sent-id"));
    }

    @Test
    @DisplayName("깨진 JSON은 400 VALIDATION_FAILED")
    void validationFailedForBrokenJson() throws Exception {
        HttpResponse<String> res = send(post("/test/errors/body", "application/json", "{not json"));

        assertThat(res.statusCode()).isEqualTo(400);
        assertErrorBody(res, "VALIDATION_FAILED");
    }

    @Test
    @DisplayName("필수 값이 비면 400 VALIDATION_FAILED")
    void validationFailedForBlankField() throws Exception {
        HttpResponse<String> res = send(post("/test/errors/body", "application/json", "{\"name\":\"  \"}"));

        assertThat(res.statusCode()).isEqualTo(400);
        assertErrorBody(res, "VALIDATION_FAILED");
    }

    @Test
    @DisplayName("지원하지 않는 메서드는 405와 Allow 헤더를 응답한다")
    void methodNotAllowedWithAllowHeader() throws Exception {
        HttpResponse<String> res = send(HttpRequest.newBuilder(uri("/test/errors/ok")).DELETE());

        assertThat(res.statusCode()).isEqualTo(405);
        assertErrorBody(res, "METHOD_NOT_ALLOWED");
        assertThat(res.headers().firstValue("Allow")).hasValueSatisfying(v -> assertThat(v).contains("GET"));
    }

    @Test
    @DisplayName("지원하지 않는 형식은 415")
    void unsupportedMediaType() throws Exception {
        HttpResponse<String> res = send(post("/test/errors/body", "text/plain", "name=a"));

        assertThat(res.statusCode()).isEqualTo(415);
        assertErrorBody(res, "UNSUPPORTED_MEDIA_TYPE");
    }

    @Test
    @DisplayName("예상하지 못한 오류는 500이고 내부 원인을 응답에 넣지 않는다")
    void internalErrorHidesCause() throws Exception {
        HttpResponse<String> res = send(get("/test/errors/boom"));

        assertThat(res.statusCode()).isEqualTo(500);
        assertErrorBody(res, "INTERNAL_ERROR");
        assertThat(res.body()).doesNotContain("db-password-1234").doesNotContain("Exception");
    }

    @Test
    @DisplayName("ApiException은 지정한 상태와 코드로 응답한다")
    void apiExceptionUsesGivenStatusAndCode() throws Exception {
        HttpResponse<String> res = send(get("/test/errors/api"));

        assertThat(res.statusCode()).isEqualTo(409);
        assertErrorBody(res, "USERNAME_UNAVAILABLE");
    }

    /** fieldErrors를 더한 뒤에도 필드 오류가 없는 응답은 예전과 같은 키만 보낸다(PR #29 리뷰). */
    @Test
    @DisplayName("필드 오류가 없는 ApiException은 code, message, requestId만 보낸다")
    void noFieldErrorsKeepsBody() throws Exception {
        JsonNode body = json.readTree(send(get("/test/errors/api")).body());

        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "requestId");
    }

    /** 기준: plasurf-docs design/api/openapi/common.yaml Error.fieldErrors (field, code) */
    @Test
    @DisplayName("필드 오류가 있는 ApiException은 fieldErrors에 field와 code를 담아 보낸다")
    void fieldErrorsSerialized() throws Exception {
        HttpResponse<String> res = send(get("/test/errors/field"));
        JsonNode body = json.readTree(res.body());

        assertThat(res.statusCode()).isEqualTo(400);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder("code", "message", "requestId", "fieldErrors");
        assertThat(body.get("code").asString()).isEqualTo("PASSWORD_INVALID");
        assertThat(body.get("fieldErrors")).hasSize(1);
        assertThat(body.get("fieldErrors").get(0).propertyNames()).containsExactlyInAnyOrder("field", "code");
        assertThat(body.get("fieldErrors").get(0).get("field").asString()).isEqualTo("password");
        assertThat(body.get("fieldErrors").get(0).get("code").asString()).isEqualTo("TOO_SHORT");
    }

    /** 기준: design/api/README.md "오류와 재시도" (Retry-After는 재시도 가능 시점을 제공할 수 있을 때만) */
    @Test
    @DisplayName("retryAfter가 없는 ApiException에는 Retry-After가 붙지 않는다")
    void noRetryAfterByDefault() throws Exception {
        HttpResponse<String> res = send(get("/test/errors/api"));

        assertThat(res.headers().firstValue("Retry-After")).isEmpty();
    }

    @Test
    @DisplayName("retryAfter가 있으면 Retry-After를 초로 올림해 붙인다")
    void retryAfterInSeconds() throws Exception {
        HttpResponse<String> res = send(get("/test/errors/limited"));

        assertThat(res.statusCode()).isEqualTo(429);
        assertThat(res.headers().firstValue("Retry-After")).hasValue("3");
    }

    /** 기준: design/api/README.md "오류와 재시도" (406). abc는 형식이 틀린 Accept다. */
    @ParameterizedTest
    @ValueSource(strings = {"application/xml", "image/png", "text/html", "abc"})
    @DisplayName("맞는 응답 형식이 없으면 406 NOT_ACCEPTABLE을 JSON으로 응답하고 ERROR 로그를 남기지 않는다")
    void notAcceptable(String accept, CapturedOutput output) throws Exception {
        LogCheck log = LogCheck.fromNow(output);

        HttpResponse<String> res = send(get("/test/errors/dto").setHeader("Accept", accept));

        assertThat(res.statusCode()).isEqualTo(406);
        assertJsonErrorBody(res, "NOT_ACCEPTABLE");
        log.lacks("오류 수준 로그", "ERROR");
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "*/*"})
    @DisplayName("맞는 Accept의 정상 응답은 그대로 200이다")
    void acceptable(String accept) throws Exception {
        HttpResponse<String> res = send(get("/test/errors/dto").setHeader("Accept", accept));

        assertThat(res.statusCode()).isEqualTo(200);
        assertThat(json.readTree(res.body()).get("name").asString()).isEqualTo("a");
    }

    /** 기준: design/api/openapi/common.yaml "ApiError" (오류 본문은 application/json) */
    @ParameterizedTest
    @ValueSource(strings = {"application/json", "application/xml", "image/png", "text/html", "abc"})
    @DisplayName("오류 응답은 Accept와 상관없이 원래 상태와 code를 JSON으로 보낸다")
    void errorsIgnoreAccept(String accept, CapturedOutput output) throws Exception {
        LogCheck log = LogCheck.fromNow(output);

        HttpResponse<String> invalid = send(post("/test/errors/body", "application/json", "{not json").setHeader("Accept", accept));
        HttpResponse<String> notFound = send(get("/no-such-path").setHeader("Accept", accept));
        HttpResponse<String> method = send(HttpRequest.newBuilder(uri("/test/errors/ok")).DELETE().header("Accept", accept));
        HttpResponse<String> mediaType = send(post("/test/errors/body", "text/plain", "name=a").setHeader("Accept", accept));
        HttpResponse<String> limited = send(get("/test/errors/limited").setHeader("Accept", accept));

        assertThat(invalid.statusCode()).isEqualTo(400);
        assertJsonErrorBody(invalid, "VALIDATION_FAILED");
        assertThat(notFound.statusCode()).isEqualTo(404);
        assertJsonErrorBody(notFound, "NOT_FOUND");
        assertThat(method.statusCode()).isEqualTo(405);
        assertJsonErrorBody(method, "METHOD_NOT_ALLOWED");
        assertThat(method.headers().firstValue("Allow")).hasValueSatisfying(v -> assertThat(v).contains("GET"));
        assertThat(mediaType.statusCode()).isEqualTo(415);
        assertJsonErrorBody(mediaType, "UNSUPPORTED_MEDIA_TYPE");
        assertThat(limited.statusCode()).isEqualTo(429);
        assertJsonErrorBody(limited, "EMAIL_CHALLENGE_RATE_LIMITED");
        assertThat(limited.headers().firstValue("Retry-After")).hasValue("3");
        log.lacks("오류 수준 로그", "ERROR");
    }

    @ParameterizedTest
    @ValueSource(strings = {"image/png", "abc"})
    @DisplayName("본문이 없는 204와 302 응답은 Accept를 따지지 않는다")
    void noBodyIgnoresAccept(String accept) throws Exception {
        HttpResponse<String> noContent = send(get("/test/errors/no-content").setHeader("Accept", accept));
        HttpResponse<String> found = send(get("/test/errors/found").setHeader("Accept", accept));

        assertThat(noContent.statusCode()).isEqualTo(204);
        assertThat(found.statusCode()).isEqualTo(302);
        assertThat(found.headers().firstValue("Location")).hasValue("/test/errors/ok");
    }

    private void assertJsonErrorBody(HttpResponse<String> res, String code) throws Exception {
        assertThat(res.headers().firstValue("Content-Type")).hasValue("application/json");
        assertErrorBody(res, code);
    }

    private void assertErrorBody(HttpResponse<String> res, String code) throws Exception {
        JsonNode body = json.readTree(res.body());
        String headerId = res.headers().firstValue(RequestIdFilter.HEADER).orElseThrow();

        assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.get("message").asString()).isNotBlank();
        assertThat(body.get("requestId").asString()).isEqualTo(headerId).startsWith("req_");
        // 해당할 때만 보내는 값이므로 빈 값으로 나가지 않아야 한다.
        assertThat(body.has("fieldErrors")).isFalse();
        assertThat(body.has("details")).isFalse();
        assertThat(res.headers().firstValue("Cache-Control")).hasValueSatisfying(v ->
                assertThat(v).contains("no-store").contains("private"));
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest.Builder get(String path) {
        return HttpRequest.newBuilder(uri(path)).GET().header("Accept", "application/json");
    }

    private HttpRequest.Builder post(String path, String contentType, String body) {
        return HttpRequest.newBuilder(uri(path))
                .header("Content-Type", contentType)
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    /** 오류 상황을 만들기 위한 테스트 전용 컨트롤러. */
    @RestController
    static class ErrorTestController {

        record Body(@NotBlank String name) {
        }

        @GetMapping("/test/errors/dto")
        Body dto() {
            return new Body("a");
        }

        @GetMapping("/test/errors/no-content")
        ResponseEntity<Void> noContent() {
            return ResponseEntity.noContent().build();
        }

        @GetMapping("/test/errors/found")
        ResponseEntity<Void> found() {
            return ResponseEntity.status(302).header("Location", "/test/errors/ok").build();
        }

        @GetMapping("/test/errors/ok")
        String ok() {
            return "ok";
        }

        @PostMapping("/test/errors/body")
        String body(@Valid @RequestBody Body body) {
            return body.name();
        }

        @GetMapping("/test/errors/boom")
        String boom() {
            throw new IllegalStateException("db-password-1234");
        }

        @GetMapping("/test/errors/field")
        String field() {
            throw new ApiException(ErrorCode.PASSWORD_INVALID, "password", "TOO_SHORT");
        }

        @GetMapping("/test/errors/api")
        String api() {
            throw new ApiException(org.springframework.http.HttpStatus.CONFLICT, "USERNAME_UNAVAILABLE", "이미 사용 중인 사용자명입니다.");
        }

        @GetMapping("/test/errors/limited")
        String limited() {
            throw new ApiException(ErrorCode.EMAIL_CHALLENGE_RATE_LIMITED, java.time.Duration.ofMillis(2_001));
        }
    }
}

package com.plasurf.api.common.error;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpStatus;

/**
 * 기능 코드에서 문서에 정의된 오류를 응답하려고 던지는 예외.
 * 예외 메시지는 로그에 남으므로 인증 비밀, 토큰, 이메일을 넣지 않는다 (docs/code-guide.md "로그").
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final String clientMessage;
    /** 다시 요청할 수 있을 때까지 남은 시간. 알 때만 둔다. 응답의 Retry-After가 된다. */
    private final Duration retryAfter;
    /** 입력 필드별 오류. 있을 때만 둔다. 응답의 fieldErrors가 된다. */
    private final List<ErrorResponse.FieldError> fieldErrors;

    public ApiException(HttpStatus status, String code, String clientMessage) {
        this(status, code, clientMessage, null, null);
    }

    public ApiException(ErrorCode errorCode) {
        this(errorCode, (Duration) null);
    }

    /** 근거: plasurf-docs design/api/README.md "오류와 재시도" (429는 재시도 가능 시점을 제공할 수 있으면 Retry-After 전달) */
    public ApiException(ErrorCode errorCode, Duration retryAfter) {
        this(errorCode.status(), errorCode.name(), errorCode.message(), retryAfter, null);
    }

    /** 근거: plasurf-docs design/api/README.md "비밀번호와 사용자명 오류" (fieldErrors의 password, username 항목) */
    public ApiException(ErrorCode errorCode, String field, String fieldCode) {
        this(errorCode.status(), errorCode.name(), errorCode.message(), null, List.of(new ErrorResponse.FieldError(field, fieldCode)));
    }

    /** 여러 필드가 함께 어긋날 때. 근거: plasurf-docs design/api/README.md "이미지 업로드 공통 규약" */
    public ApiException(ErrorCode errorCode, List<ErrorResponse.FieldError> fieldErrors) {
        this(errorCode.status(), errorCode.name(), errorCode.message(), null, List.copyOf(fieldErrors));
    }

    private ApiException(HttpStatus status, String code, String clientMessage, Duration retryAfter,
            List<ErrorResponse.FieldError> fieldErrors) {
        super(code);
        this.status = status;
        this.code = code;
        this.clientMessage = clientMessage;
        this.retryAfter = retryAfter;
        this.fieldErrors = fieldErrors;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public String clientMessage() {
        return clientMessage;
    }

    public Optional<Duration> retryAfter() {
        return Optional.ofNullable(retryAfter);
    }

    /** 없으면 null이라 응답에서 fieldErrors가 빠진다. */
    public List<ErrorResponse.FieldError> fieldErrors() {
        return fieldErrors;
    }
}

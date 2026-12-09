package com.plasurf.api.common.error;

import org.springframework.http.HttpStatus;

/**
 * 기능 코드에서 문서에 정의된 오류를 응답하려고 던지는 예외.
 * 예외 메시지는 로그에 남으므로 인증 비밀, 토큰, 이메일을 넣지 않는다 (docs/code-guide.md "로그").
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final String clientMessage;

    public ApiException(HttpStatus status, String code, String clientMessage) {
        super(code);
        this.status = status;
        this.code = code;
        this.clientMessage = clientMessage;
    }

    public ApiException(ErrorCode errorCode) {
        this(errorCode.status(), errorCode.name(), errorCode.message());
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
}

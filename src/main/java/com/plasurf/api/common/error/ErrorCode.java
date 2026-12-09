package com.plasurf.api.common.error;

import org.springframework.http.HttpStatus;

/**
 * 공통 오류 코드. 기능별 코드는 해당 기능을 만들 때 문서에 정의된 이름으로 추가한다.
 *
 * VALIDATION_FAILED: plasurf-docs design/api/README.md "오류와 재시도"
 * 나머지 4개: 문서에 코드가 없어 HTTP 상태 이름으로 정했다 (2026-12-09 결정).
 */
public enum ErrorCode {

    VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "입력값을 확인해 주세요."),
    NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 대상을 찾을 수 없습니다."),
    METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청 방식입니다."),
    UNSUPPORTED_MEDIA_TYPE(HttpStatus.UNSUPPORTED_MEDIA_TYPE, "지원하지 않는 요청 형식입니다."),
    // 문서: 메시지에 내부 원인을 노출하지 않는다.
    INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다. 잠시 후 다시 시도해 주세요.");

    private final HttpStatus status;
    private final String message;

    ErrorCode(HttpStatus status, String message) {
        this.status = status;
        this.message = message;
    }

    public HttpStatus status() {
        return status;
    }

    public String message() {
        return message;
    }
}

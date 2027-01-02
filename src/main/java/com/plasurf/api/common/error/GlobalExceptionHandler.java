package com.plasurf.api.common.error;

import com.plasurf.api.common.web.CacheHeaders;
import com.plasurf.api.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 컨트롤러까지 온 요청의 오류를 문서의 공통 오류 형식으로 바꾼다.
 *
 * 근거: plasurf-docs design/api/README.md "오류와 재시도", design/api/openapi/common.yaml "ApiError"
 * 주의: 필터 단계에서 난 오류(앞으로 붙일 보안 필터 등)는 여기로 오지 않는다. 그때 따로 맞춘다.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /**
     * 다시 요청할 수 있는 때를 알면 Retry-After(초)를 붙인다. 초보다 작은 나머지는 올린다. 내리면 너무 일찍 다시 와서 또 거절된다.
     * 근거: plasurf-docs design/api/README.md "오류와 재시도" (429), "이메일 코드 오류" (EMAIL_CHALLENGE_RATE_LIMITED)
     */
    @ExceptionHandler(ApiException.class)
    ResponseEntity<ErrorResponse> handleApi(ApiException e, HttpServletRequest request) {
        HttpHeaders headers = new HttpHeaders();
        e.retryAfter().ifPresent(wait -> {
            long seconds = wait.toSeconds() + (wait.toNanosPart() > 0 ? 1 : 0);
            headers.set(HttpHeaders.RETRY_AFTER, Long.toString(Math.max(seconds, 0)));
        });
        return respond(e.status(), e.code(), e.clientMessage(), e.fieldErrors(), request, headers);
    }

    /** 문서: 필수 값이 빠졌거나 값의 타입이 틀리면 공통 400 VALIDATION_FAILED. */
    @ExceptionHandler({
        MethodArgumentNotValidException.class,
        HandlerMethodValidationException.class,
        HttpMessageNotReadableException.class,
        MissingServletRequestParameterException.class,
        MissingRequestHeaderException.class,
        MethodArgumentTypeMismatchException.class
    })
    ResponseEntity<ErrorResponse> handleValidation(Exception e, HttpServletRequest request) {
        return respond(ErrorCode.VALIDATION_FAILED, request, new HttpHeaders());
    }

    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ErrorResponse> handleNotFound(NoResourceFoundException e, HttpServletRequest request) {
        return respond(ErrorCode.NOT_FOUND, request, new HttpHeaders());
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ErrorResponse> handleMethod(HttpRequestMethodNotSupportedException e, HttpServletRequest request) {
        HttpHeaders headers = new HttpHeaders();
        if (e.getSupportedHttpMethods() != null) {
            headers.setAllow(e.getSupportedHttpMethods());
        }
        return respond(ErrorCode.METHOD_NOT_ALLOWED, request, headers);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    ResponseEntity<ErrorResponse> handleMediaType(HttpMediaTypeNotSupportedException e, HttpServletRequest request) {
        return respond(ErrorCode.UNSUPPORTED_MEDIA_TYPE, request, new HttpHeaders());
    }

    /**
     * 오류가 없는 요청인데 Accept에 맞는 형식이 없거나 Accept 형식이 틀린 경우. 클라이언트 잘못이라 로그를 남기지 않는다.
     * 주의: 본문을 쓸 때 판정하므로 쓰기 요청은 처리를 마친 뒤에 406이 난다.
     */
    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    ResponseEntity<ErrorResponse> handleNotAcceptable(HttpMediaTypeNotAcceptableException e, HttpServletRequest request) {
        return respond(ErrorCode.NOT_ACCEPTABLE, request, new HttpHeaders());
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorResponse> handleUnexpected(Exception e, HttpServletRequest request) {
        // 원인은 서버 로그에만 남기고 응답에는 공통 메시지만 보낸다.
        log.error("처리하지 못한 오류", e);
        return respond(ErrorCode.INTERNAL_ERROR, request, new HttpHeaders());
    }

    private ResponseEntity<ErrorResponse> respond(ErrorCode code, HttpServletRequest request, HttpHeaders headers) {
        return respond(code.status(), code.name(), code.message(), null, request, headers);
    }

    private ResponseEntity<ErrorResponse> respond(HttpStatus status, String code, String message,
            List<ErrorResponse.FieldError> fieldErrors, HttpServletRequest request, HttpHeaders headers) {
        // 문서: 오류 응답에는 Cache-Control: private, no-store
        headers.setCacheControl(CacheHeaders.PRIVATE_NO_STORE);
        // 형식을 정해 두지 않으면 Accept를 따지다가 오류 본문까지 쓰지 못해 상태와 code를 잃는다.
        headers.setContentType(MediaType.APPLICATION_JSON);
        ErrorResponse body = new ErrorResponse(code, message, RequestIdFilter.current(request), fieldErrors, null);
        return ResponseEntity.status(status).headers(headers).body(body);
    }
}

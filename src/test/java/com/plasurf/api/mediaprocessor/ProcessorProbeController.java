package com.plasurf.api.mediaprocessor;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * 테스트 전용. mediaprocessor 패키지에 둔 빈이 처리기에는 들어가고 회원 API에는 들어가지 않는지 확인한다.
 *
 * 주의: 테스트 소스에 있어도 컴포넌트 스캔 대상이다. 회원 API 테스트가 이 빈을 만들면 프로필 분리가 깨진 것이다.
 */
@RestController
public class ProcessorProbeController {

    public static final String PATH = "/events/probe";
    public static final String FAILING_PATH = "/events/probe/failure";
    public static final String SECRET_IN_EXCEPTION = "probe-secret-value";

    @RequestMapping(path = PATH, method = {RequestMethod.GET, RequestMethod.POST})
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void probe() {
    }

    @GetMapping(FAILING_PATH)
    void fail() {
        throw new IllegalStateException(SECRET_IN_EXCEPTION);
    }
}

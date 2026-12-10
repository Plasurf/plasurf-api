package com.plasurf.api.auth.service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 회원이 새로 정하는 비밀번호(가입, 첫 설정, 재설정)의 길이와 차단 목록 규칙.
 * 근거: plasurf-docs design/api/README.md "비밀번호와 사용자명 오류", design/authentication.md "비밀번호 설정과 재설정"
 * 주의: 비밀번호는 예외 메시지와 로그에 넣지 않는다(docs/code-guide.md "9. 로그").
 */
@Component
public class PasswordPolicy {

    /** 근거: design/api/README.md "비밀번호와 사용자명 오류" (최소 길이는 회원 10자, 최대는 128자) */
    public static final int MIN_LENGTH = 10;
    public static final int MAX_LENGTH = 128;

    private static final String BUNDLED_LIST = "/password-blocklist.txt";

    public enum Rejection { TOO_SHORT, TOO_LONG, BLOCKED }

    /** 소문자로 바꾼 차단 항목 */
    private final Set<String> blocked;

    /** 저장소에 넣은 차단 목록을 쓴다. */
    @Autowired
    public PasswordPolicy() {
        this(readBundledList());
    }

    public PasswordPolicy(Set<String> blocked) {
        this.blocked = blocked.stream().map(entry -> entry.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
    }

    /** 저장소에 넣은 차단 목록(src/main/resources/password-blocklist.txt). #으로 시작하는 줄은 출처 설명이다. */
    public static PasswordPolicy fromBundledList() {
        return new PasswordPolicy();
    }

    private static Set<String> readBundledList() {
        try (InputStream in = PasswordPolicy.class.getResourceAsStream(BUNDLED_LIST)) {
            if (in == null) {
                throw new IllegalStateException(BUNDLED_LIST + "가 없다");
            }
            return new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)).lines()
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .collect(Collectors.toSet());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 앞뒤 공백은 지우지 않고 NFC로 바꾼 뒤 코드 포인트 수를 센다. 차단 목록은 그 값을 소문자로 바꿔 비교한다. */
    public Optional<Rejection> check(String raw) {
        String normalized = Normalizer.normalize(raw, Normalizer.Form.NFC);
        int length = normalized.codePointCount(0, normalized.length());
        if (length < MIN_LENGTH) {
            return Optional.of(Rejection.TOO_SHORT);
        }
        if (length > MAX_LENGTH) {
            return Optional.of(Rejection.TOO_LONG);
        }
        if (blocked.contains(normalized.toLowerCase(Locale.ROOT))) {
            return Optional.of(Rejection.BLOCKED);
        }
        return Optional.empty();
    }
}

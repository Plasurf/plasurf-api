package com.plasurf.api.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.boot.test.system.CapturedOutput;

/**
 * 테스트가 남긴 로그를 확인한다. 테스트는 {@link CapturedOutput}의 문자열을 직접 읽지 않고 이 도우미를 쓴다.
 *
 * 이유: 로그 문자열을 AssertJ에 넘기면 실패할 때 로그 전체와 찾던 값(코드, 이메일, 토큰)이 테스트 출력에 남는다.
 * 그래서 참과 거짓만 단언하고, 없어야 할 값은 넘겨받은 이름으로만 알린다.
 */
public final class LogCheck {

    private final CapturedOutput output;
    private final int start;

    private LogCheck(CapturedOutput output, int start) {
        this.output = output;
        this.start = start;
    }

    /** 테스트 시작부터 남은 로그를 본다. */
    public static LogCheck all(CapturedOutput output) {
        return new LogCheck(output, 0);
    }

    /** 지금부터 남는 로그만 본다. 확인할 동작을 실행하기 전에 만든다. */
    public static LogCheck fromNow(CapturedOutput output) {
        return new LogCheck(output, output.getAll().length());
    }

    /** 있어야 할 문구다. 비밀이 아닌 값만 넘긴다. 실패 메시지에 그대로 나온다. */
    public LogCheck has(String text) {
        assertThat(log().contains(text)).as("로그에 있어야 한다: " + text).isTrue();
        return this;
    }

    /** 문구를 모두 담은 줄이 하나는 있어야 한다. 문구는 실패 메시지에 그대로 나온다. */
    public LogCheck hasLine(String... texts) {
        assertThat(lines(texts) > 0).as("로그에 있어야 하는 줄: " + String.join(", ", texts)).isTrue();
        return this;
    }

    /** 문구를 모두 담은 줄이 정확히 count개여야 한다. 문구는 실패 메시지에 그대로 나온다. */
    public LogCheck hasLines(long count, String... texts) {
        assertThat(lines(texts)).as("로그의 줄 수: " + String.join(", ", texts)).isEqualTo(count);
        return this;
    }

    public LogCheck lacks(String name, String value) {
        return absent(name, log().contains(value));
    }

    public LogCheck lacksIgnoringCase(String name, String value) {
        return absent(name, log().toLowerCase(Locale.ROOT).contains(value.toLowerCase(Locale.ROOT)));
    }

    /** 숫자 코드는 시각 같은 다른 숫자 안에 우연히 있을 수 있어 앞뒤가 숫자가 아닌 것만 찾는다. */
    public LogCheck lacksCode(String name, String code) {
        return absent(name, Pattern.compile("(?<![0-9])" + Pattern.quote(code) + "(?![0-9])").matcher(log()).find());
    }

    private LogCheck absent(String name, boolean found) {
        assertThat(found).as("로그에 " + name).isFalse();
        return this;
    }

    private long lines(String... texts) {
        return log().lines().filter(line -> Arrays.stream(texts).allMatch(line::contains)).count();
    }

    private String log() {
        return output.getAll().substring(start);
    }
}

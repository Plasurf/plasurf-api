package com.plasurf.api.support;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
@DisplayName("로그 확인 도우미")
class LogCheckTest {

    private static final String SECRET = "Secret-Value@example.com";

    @Test
    @DisplayName("fromNow는 만든 뒤의 로그만 보고, all은 처음부터 본다")
    void startsFromMark(CapturedOutput output) {
        System.out.println("before " + SECRET);
        LogCheck logs = LogCheck.fromNow(output);
        System.out.println("after");

        assertThatCode(() -> logs.has("after").lacks("이메일", SECRET)).doesNotThrowAnyException();
        assertThatThrownBy(() -> logs.has("before")).isInstanceOf(AssertionError.class);
        assertThatCode(() -> LogCheck.all(output).has("before " + SECRET)).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("없어야 할 값이 있으면 이름만 알리고, 값과 로그는 실패 메시지에 넣지 않는다")
    void hidesValueAndLog(CapturedOutput output) {
        LogCheck logs = LogCheck.fromNow(output);
        System.out.println("surrounding-log " + SECRET + " code=123456");

        assertHidden(() -> logs.lacks("이메일", SECRET), "이메일");
        assertHidden(() -> logs.lacksIgnoringCase("이메일", SECRET.toUpperCase()), "이메일");
        assertHidden(() -> logs.lacksCode("코드", "123456"), "코드");
    }

    @Test
    @DisplayName("대소문자가 다르면 lacks는 통과하고 lacksIgnoringCase는 실패한다")
    void comparesCase(CapturedOutput output) {
        LogCheck logs = LogCheck.fromNow(output);
        System.out.println(SECRET);

        assertThatCode(() -> logs.lacks("이메일", SECRET.toLowerCase())).doesNotThrowAnyException();
        assertThatThrownBy(() -> logs.lacksIgnoringCase("이메일", SECRET.toLowerCase())).isInstanceOf(AssertionError.class);
    }

    @Test
    @DisplayName("lacksCode는 앞이나 뒤에 다른 숫자가 붙은 것은 코드로 보지 않는다")
    void matchesCodeOnDigitBoundary(CapturedOutput output) {
        LogCheck embedded = LogCheck.fromNow(output);
        System.out.println("9123456 1234567");
        assertThatCode(() -> embedded.lacksCode("코드", "123456")).doesNotThrowAnyException();

        for (String line : new String[] {"123456", "code=123456,", "a123456b"}) {
            LogCheck bounded = LogCheck.fromNow(output);
            System.out.println(line);
            assertThatThrownBy(() -> bounded.lacksCode("코드", "123456")).as(line).isInstanceOf(AssertionError.class);
        }
    }

    @Test
    @DisplayName("줄 확인은 문구가 모두 같은 줄에 있는 것만 세고, 실패 메시지에 문구를 보여 준다")
    void countsLines(CapturedOutput output) {
        LogCheck logs = LogCheck.fromNow(output);
        System.out.println("WARN first");
        System.out.println("INFO second");

        assertThatCode(() -> logs.hasLine("WARN", "first").hasLines(1, "WARN").hasLines(0, "WARN", "second"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> logs.hasLine("WARN", "second")).isInstanceOf(AssertionError.class).hasMessageContaining("WARN, second");
        assertThatThrownBy(() -> logs.hasLines(2, "WARN")).isInstanceOf(AssertionError.class).hasMessageContaining("WARN");
        assertThatThrownBy(() -> logs.has("third")).isInstanceOf(AssertionError.class).hasMessageContaining("third");
    }

    private static void assertHidden(ThrowingCallable check, String name) {
        assertThatThrownBy(check)
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("로그에 " + name)
                .message()
                .doesNotContainIgnoringCase(SECRET)
                .doesNotContain("123456")
                .doesNotContain("surrounding-log");
    }
}

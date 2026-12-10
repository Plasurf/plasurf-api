package com.plasurf.api.auth.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.auth.service.PasswordPolicy.Rejection;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 기준: plasurf-docs design/api/README.md "비밀번호와 사용자명 오류"(회원 최소 10자, 최대 128자, TOO_SHORT, TOO_LONG, BLOCKED),
 *       design/authentication.md "비밀번호 설정과 재설정"(앞뒤 공백 보존, NFC 뒤 코드 포인트 수, 차단 목록은 NFC 뒤 대소문자 무시)
 */
@DisplayName("회원 비밀번호 정책")
class PasswordPolicyTest {

    private final PasswordPolicy policy = new PasswordPolicy(Set.of("1q2w3e4r5t", "washington"));

    @Test
    @DisplayName("최소 길이와 같은 10자는 통과한다")
    void acceptsMinLength() {
        assertThat(policy.check("a".repeat(10))).isEmpty();
    }

    @Test
    @DisplayName("9자는 TOO_SHORT다")
    void rejectsBelowMin() {
        assertThat(policy.check("a".repeat(9))).contains(Rejection.TOO_SHORT);
    }

    @Test
    @DisplayName("최대 길이와 같은 128자는 통과하고 129자는 TOO_LONG이다")
    void maxLengthBoundary() {
        assertThat(policy.check("a".repeat(128))).isEmpty();
        assertThat(policy.check("a".repeat(129))).contains(Rejection.TOO_LONG);
    }

    @Test
    @DisplayName("앞뒤 공백을 지우지 않고 센다")
    void countsSurroundingSpaces() {
        assertThat(policy.check(" abcdefgh ")).isEmpty();
    }

    @Test
    @DisplayName("코드 포인트로 센다: 이모지는 UTF-16 두 칸이지만 한 자다")
    void countsCodePoints() {
        assertThat(policy.check("😀".repeat(5))).contains(Rejection.TOO_SHORT);
        assertThat(policy.check("😀".repeat(128))).isEmpty();
    }

    @Test
    @DisplayName("NFC로 바꾼 뒤 센다: 결합 문자로 쓴 é 5개와 a 5개는 NFD로 15칸이지만 10자다")
    void countsAfterNfc() {
        String decomposed = "é".repeat(5) + "a".repeat(5);

        assertThat(policy.check(decomposed)).isEmpty();
        assertThat(policy.check("é".repeat(9))).contains(Rejection.TOO_SHORT);
    }

    @Test
    @DisplayName("차단 목록은 대소문자를 무시한다")
    void blocksIgnoringCase() {
        assertThat(policy.check("1Q2W3E4R5T")).contains(Rejection.BLOCKED);
        assertThat(policy.check("Washington")).contains(Rejection.BLOCKED);
    }

    @Test
    @DisplayName("앞뒤 공백이 붙으면 다른 비밀번호라 차단하지 않는다")
    void surroundingSpacesMakeDifferentPassword() {
        assertThat(policy.check(" washington")).isEmpty();
    }

    @Test
    @DisplayName("저장소의 차단 목록 파일을 읽는다")
    void loadsBundledList() {
        PasswordPolicy bundled = PasswordPolicy.fromBundledList();

        assertThat(bundled.check("qwertyuiop")).contains(Rejection.BLOCKED);
        assertThat(bundled.check("1234567890")).contains(Rejection.BLOCKED);
        assertThat(bundled.check("plasurf-surfing-2026")).isEmpty();
    }
}

package com.plasurf.api.profile.entity;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 기준: plasurf-docs policies/product-policy.md "프로필 정보"(1~30자, 영문 소문자, 숫자, 밑줄, 마침표),
 *       "사용자명 등록·변경과 재사용", design/data-model.md profiles
 */
@DisplayName("사용자명")
class UsernameTest {

    @Nested
    @DisplayName("정규화")
    class Normalize {

        @Test
        @DisplayName("영문 대문자를 소문자로 바꾼다")
        void lowersAsciiUppercase() {
            Username username = Username.normalize("Surf_Er.01");

            assertThat(username.value()).isEqualTo("surf_er.01");
        }

        @Test
        @DisplayName("앞뒤 공백은 지우지 않는다")
        void keepsSurroundingSpaces() {
            Username username = Username.normalize(" surfer ");

            assertThat(username.value()).isEqualTo(" surfer ");
            assertThat(username.isWellFormed()).isFalse();
        }

        /** Java toLowerCase는 켈빈 기호(U+212A)를 k로, İ(U+0130)를 i와 결합 점으로 바꾼다. 영문 대문자만 바꿔야 한다. */
        @Test
        @DisplayName("영문이 아닌 대문자는 바꾸지 않아 형식 위반이다")
        void keepsNonAsciiUppercase() {
            Username kelvin = Username.normalize("Kim");
            Username dotted = Username.normalize("İstanbul");

            assertThat(kelvin.value()).isEqualTo("Kim");
            assertThat(kelvin.isWellFormed()).isFalse();
            assertThat(dotted.value()).isEqualTo("İstanbul");
            assertThat(dotted.isWellFormed()).isFalse();
        }
    }

    @Nested
    @DisplayName("형식")
    class Format {

        @ParameterizedTest
        @ValueSource(strings = {"a", "7", "surfer", "surf_er", "surf.er", "_surfer_", "__a__", "a_._b", "s.u.r.f"})
        @DisplayName("규칙에 맞으면 형식이 맞다")
        void accepts(String value) {
            assertThat(Username.normalize(value).isWellFormed()).isTrue();
        }

        @Test
        @DisplayName("최대 길이와 같으면 형식이 맞다")
        void acceptsMaxLength() {
            assertThat(Username.normalize("a".repeat(Username.MAX_LENGTH)).isWellFormed()).isTrue();
        }

        @Test
        @DisplayName("최대 길이를 넘으면 형식 위반이다")
        void rejectsTooLong() {
            assertThat(Username.normalize("a".repeat(Username.MAX_LENGTH + 1)).isWellFormed()).isFalse();
        }

        @ParameterizedTest
        @ValueSource(strings = {"", "surf er", "surf-er", "surf@er", "서퍼", "surfér", "surf\ter", "surfer\n"})
        @DisplayName("비었거나 허용하지 않은 문자가 있으면 형식 위반이다")
        void rejectsCharacters(String value) {
            assertThat(Username.normalize(value).isWellFormed()).isFalse();
        }

        @ParameterizedTest
        @ValueSource(strings = {"_", "___", ".", "_._"})
        @DisplayName("영문이나 숫자가 하나도 없으면 형식 위반이다")
        void rejectsWithoutLetterOrDigit(String value) {
            assertThat(Username.normalize(value).isWellFormed()).isFalse();
        }

        @ParameterizedTest
        @ValueSource(strings = {".surfer", "surfer.", "surf..er"})
        @DisplayName("마침표가 처음, 끝, 연속이면 형식 위반이다")
        void rejectsDotPosition(String value) {
            assertThat(Username.normalize(value).isWellFormed()).isFalse();
        }
    }

    @Nested
    @DisplayName("예약어")
    class Reserved {

        @ParameterizedTest
        @ValueSource(strings = {"plasurf", "admin", "support", "help", "system", "security", "ADMIN"})
        @DisplayName("정규화한 이름이 예약어와 정확히 일치하면 예약어다")
        void matchesExactly(String value) {
            assertThat(Username.normalize(value).isReserved()).isTrue();
        }

        @ParameterizedTest
        @ValueSource(strings = {"admin1", "plasurf_kr", "my.help", "systems"})
        @DisplayName("예약어를 포함만 하면 예약어가 아니다")
        void allowsContaining(String value) {
            assertThat(Username.normalize(value).isReserved()).isFalse();
        }
    }
}

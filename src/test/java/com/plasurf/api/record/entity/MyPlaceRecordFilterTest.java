package com.plasurf.api.record.entity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.plasurf.api.common.error.ApiException;
import java.text.Normalizer;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * 기준: plasurf-docs design/api/places-and-records.md "내 장소 기록 목록 조회", design/api/openapi/member/records.yaml listMyPlaceRecords,
 *       policies/product-policy.md "공통 입력 기준", design/api/README.md "페이지 조회"(같은 조회 조건의 커서만 받는다)
 */
@DisplayName("내 장소 기록 목록 조건")
class MyPlaceRecordFilterTest {

    @Test
    @DisplayName("view만 보내면 필터는 없고 커서 조건에는 view만 든다")
    void viewOnly() {
        MyPlaceRecordFilter filter = MyPlaceRecordFilter.parse("saved", null, null, null);

        assertThat(filter).isEqualTo(new MyPlaceRecordFilter(RecordView.SAVED, null, null, null));
        assertThat(filter.cursorConditions()).isEqualTo(Map.of("view", "saved"));
    }

    @Test
    @DisplayName("모든 조건을 API 값으로 커서 조건에 넣는다. unset은 방문 상태 NONE이다")
    void allConditions() {
        MyPlaceRecordFilter filter = MyPlaceRecordFilter.parse("all", "unset", "closeFriends", "카페");

        assertThat(filter).isEqualTo(new MyPlaceRecordFilter(RecordView.ALL, VisitStatus.NONE, RecordVisibility.CLOSE_FRIENDS, "카페"));
        assertThat(filter.cursorConditions())
                .isEqualTo(Map.of("view", "all", "visitStatus", "unset", "visibility", "closeFriends", "nameKey", "카페"));
    }

    @Test
    @DisplayName("visitStatus의 wantToGo, visited는 DB 값 WANT_TO_VISIT, VISITED에 맞는다")
    void visitStatusValues() {
        assertThat(MyPlaceRecordFilter.parse("all", "wantToGo", null, null).visitStatus().dbValue()).isEqualTo("WANT_TO_VISIT");
        assertThat(MyPlaceRecordFilter.parse("all", "visited", null, null).visitStatus().dbValue()).isEqualTo("VISITED");
        assertThat(MyPlaceRecordFilter.parse("all", "unset", null, null).visitStatus().dbValue()).isEqualTo("NONE");
    }

    @Test
    @DisplayName("검색어는 NFC로 정규화하고 위치에 관계없이 공백을 지운다")
    void normalizesPlaceName() {
        String raw = "\t " + Normalizer.normalize("성수  카페", Normalizer.Form.NFD) + "\n";

        MyPlaceRecordFilter filter = MyPlaceRecordFilter.parse("all", null, null, raw);

        assertThat(filter.placeName()).isEqualTo("성수카페");
        assertThat(filter.cursorConditions()).containsEntry("nameKey", "성수카페");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "\t\n"})
    @DisplayName("정리 뒤 빈 검색어는 조건이 없고 커서 조건에도 넣지 않는다")
    void blankPlaceNameIsNoCondition(String q) {
        MyPlaceRecordFilter filter = MyPlaceRecordFilter.parse("all", null, null, q);

        assertThat(filter.placeName()).isNull();
        assertThat(filter.cursorConditions()).doesNotContainKey("nameKey");
    }

    @ParameterizedTest
    @ValueSource(strings = {"\u0000", "a\u0000", "\u0000b", " \u0000 ", "카\u0000페"})
    @DisplayName("검색어에 널 문자가 있으면 위치와 관계없이 400 VALIDATION_FAILED")
    void rejectsNulInPlaceName(String q) {
        assertValidationFailed(() -> MyPlaceRecordFilter.parse("all", null, null, q));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "SAVED", "Saved", "mine", "saved,all"})
    @DisplayName("view가 정한 값이 아니면 400 VALIDATION_FAILED")
    void rejectsView(String view) {
        assertValidationFailed(() -> MyPlaceRecordFilter.parse(view, null, null, null));
    }

    @Test
    @DisplayName("view가 없으면 400 VALIDATION_FAILED")
    void requiresView() {
        assertValidationFailed(() -> MyPlaceRecordFilter.parse(null, null, null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "none", "NONE", "Unset", "wantToVisit", "WANT_TO_VISIT", "visited,unset"})
    @DisplayName("visitStatus가 정한 값이 아니면 400 VALIDATION_FAILED. 응답에 null로 나가는 NONE의 API 값(null)도 쿼리 값이 아니다")
    void rejectsVisitStatus(String visitStatus) {
        assertValidationFailed(() -> MyPlaceRecordFilter.parse("all", visitStatus, null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "PUBLIC", "close_friends", "friends"})
    @DisplayName("visibility가 정한 값이 아니면 400 VALIDATION_FAILED")
    void rejectsVisibility(String visibility) {
        assertValidationFailed(() -> MyPlaceRecordFilter.parse("all", null, visibility, null));
    }

    private static void assertValidationFailed(Runnable parse) {
        assertThatThrownBy(parse::run).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
    }
}

package com.plasurf.api.place.dto;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.infra.storage.BaseUrlPlacePhotoUrls;
import com.plasurf.api.place.entity.PlaceCard;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/api/places-and-records.md "장소 응답 형식", openapi common.yaml PlacePublicFields, components.yaml PlaceViewer */
@DisplayName("장소 요약")
class PlaceSummaryTest {

    @Test
    @DisplayName("영업 상태는 operating, temporarilyClosed, closed로, 방문 상태는 wantToGo, visited, NONE이면 null로 바꾼다")
    void convertsStatuses() {
        assertThat(summary("OPERATING", "WANT_TO_VISIT").businessStatus()).isEqualTo("operating");
        assertThat(summary("TEMPORARILY_CLOSED", "VISITED").businessStatus()).isEqualTo("temporarilyClosed");
        assertThat(summary("CLOSED", null).businessStatus()).isEqualTo("closed");
        assertThat(summary("OPERATING", "WANT_TO_VISIT").viewer().visitStatus()).isEqualTo("wantToGo");
        assertThat(summary("OPERATING", "VISITED").viewer().visitStatus()).isEqualTo("visited");
        assertThat(summary("OPERATING", "NONE").viewer().visitStatus()).isNull();
        assertThat(summary("OPERATING", null).viewer().visitStatus()).isNull();
    }

    @Test
    @DisplayName("행정구역 이름이 하나도 없으면 region은 null, 사진 키가 없으면 photo는 null이다")
    void nullRegionAndPhoto() {
        PlaceSummary summary = summary("OPERATING", null);

        assertThat(summary.region()).isNull();
        assertThat(summary.photo()).isNull();
    }

    @Test
    @DisplayName("사진 키가 있으면 받은 함수로 URL을 만든다")
    void photoUrl() {
        PlaceCard card = new PlaceCard(UUID.randomUUID(), "장소", null, null, null, "마포구", null, 37.5, 127.0,
                new PlaceCard.Category("cafe", "카페", "coffee"), "OPERATING", "places/1.webp", false, false, 0, null);

        PlaceSummary summary = PlaceSummary.of(card, key -> Optional.of("https://x.test/" + key));

        assertThat(summary.photo().url()).isEqualTo("https://x.test/places/1.webp");
        assertThat(summary.region()).isEqualTo(new PlaceSummary.Region(null, "마포구", null));
    }

    private static PlaceSummary summary(String businessStatus, String visitStatus) {
        PlaceCard card = new PlaceCard(UUID.randomUUID(), "장소", null, null, null, null, null, 37.5, 127.0,
                new PlaceCard.Category("cafe", "카페", "coffee"), businessStatus, null, false, false, 0, visitStatus);
        return PlaceSummary.of(card, Optional::of);
    }

    /** PR #53 리뷰 사용자 결정: 운영 서명 구현 전에는 기준 주소를 두지 않아 사진이 있는 장소도 photo가 null이다. */
    @Test
    @DisplayName("사진 키가 있어도 사진 주소 설정이 비어 있으면 photo는 null이다")
    void nullPhotoWithoutBaseUrl() {
        PlaceCard card = new PlaceCard(UUID.randomUUID(), "장소", null, null, null, null, null, 37.5, 127.0,
                new PlaceCard.Category("cafe", "카페", "coffee"), "OPERATING", "places/1.webp", false, false, 0, null);

        PlaceSummary summary = PlaceSummary.of(card, new BaseUrlPlacePhotoUrls("")::urlOf);

        assertThat(summary.photo()).isNull();
    }
}

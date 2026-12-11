package com.plasurf.api.place.dto;

import static org.assertj.core.api.Assertions.assertThat;

import com.plasurf.api.infra.storage.BaseUrlPlacePhotoUrls;
import com.plasurf.api.place.entity.PlaceCard;
import com.plasurf.api.place.entity.PlaceDetailInfo;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/api/places-and-records.md "장소 응답 형식"의 PlaceDetail, openapi member/places.yaml PlacePublicDetail */
@DisplayName("장소 상세의 공용 정보")
class PlacePublicDetailTest {

    private static final PlaceCard.Category CATEGORY = new PlaceCard.Category("bookstore", "서점", "book");

    @Test
    @DisplayName("사진 기준 주소가 비어 주소를 만들 수 없으면 photos는 []이고 photo는 null이다")
    void noPhotoBaseUrl() {
        PlacePublicDetail detail = PlacePublicDetail.of(info(List.of("places/a.webp", "places/b.webp")), new BaseUrlPlacePhotoUrls("")::urlOf);

        assertThat(detail.photos()).isEmpty();
        assertThat(detail.photo()).isNull();
    }

    @Test
    @DisplayName("사진 기준 주소가 있으면 순서대로 URL을 만들고 첫 사진이 photo다")
    void photoUrls() {
        PlacePublicDetail detail = PlacePublicDetail.of(info(List.of("places/a.webp", "places/b.webp")),
                new BaseUrlPlacePhotoUrls("https://cdn.example.com/")::urlOf);

        assertThat(detail.photos()).extracting(PlaceSummary.Photo::url)
                .containsExactly("https://cdn.example.com/places/a.webp", "https://cdn.example.com/places/b.webp");
        assertThat(detail.photo().url()).isEqualTo("https://cdn.example.com/places/a.webp");
    }

    private static PlaceDetailInfo info(List<String> photoKeys) {
        return new PlaceDetailInfo(UUID.randomUUID(), "장소", null, null, null, null, null, null, null, 37.5, 127.0, CATEGORY, "TEMPORARILY_CLOSED",
                photoKeys, List.of(CATEGORY), List.of());
    }
}

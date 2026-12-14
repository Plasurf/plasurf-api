package com.plasurf.api.place.dto;

import com.plasurf.api.place.entity.PlaceCard;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * 장소 요약. 근거: plasurf-docs design/api/openapi/member/components.yaml PlaceSummary, PlaceViewer,
 *       common.yaml PlacePublicFields, Region, Position, PlaceCategory, PublicPhoto, design/api/places-and-records.md "장소 응답 형식"
 *
 * @param region 확인된 이름이 하나도 없으면 null. 확인되지 않은 단계는 null
 * @param photo 공용 사진이 없거나, 사진 주소를 만들 수단이 설정되지 않았으면 null(BaseUrlPlacePhotoUrls)
 * @param viewer 비회원이면 null
 */
public record PlaceSummary(UUID id, String name, String roadAddress, String lotAddress, Region region, Position position,
        Category primaryCategory, String businessStatus, Photo photo, Viewer viewer) {

    /** @param photoUrl 공용 사진의 객체 키를 URL로 바꾼다(PlacePhotoUrls). 빈 값이면 photo는 null이다 */
    public static PlaceSummary of(PlaceCard card, Function<String, Optional<String>> photoUrl) {
        return new PlaceSummary(card.id(), card.name(), card.roadAddress(), card.lotAddress(),
                Region.of(card.sido(), card.sigungu(), card.eupmyeondong()), new Position(card.latitude(), card.longitude()),
                new Category(card.primaryCategory().code(), card.primaryCategory().name(), card.primaryCategory().iconCode()),
                businessStatus(card.businessStatus()),
                Optional.ofNullable(card.photoStorageKey()).flatMap(photoUrl).map(Photo::new).orElse(null),
                new Viewer(card.savedByMe(), card.savedByFollowing(), card.savedProfileCount(), visitStatus(card.visitStatus())));
    }

    /** 비회원 응답. viewer는 null이다. */
    public static PlaceSummary publicOf(PlaceCard card, Function<String, Optional<String>> photoUrl) {
        PlaceSummary summary = of(card, photoUrl);
        return new PlaceSummary(summary.id(), summary.name(), summary.roadAddress(), summary.lotAddress(), summary.region(),
                summary.position(), summary.primaryCategory(), summary.businessStatus(), summary.photo(), null);
    }

    /** DB 값을 응답 enum으로 바꾼다. 모르는 값은 스키마 위반이라 조용히 넘기지 않는다. */
    static String businessStatus(String value) {
        return switch (value) {
            case "OPERATING" -> "operating";
            case "TEMPORARILY_CLOSED" -> "temporarilyClosed";
            case "CLOSED" -> "closed";
            default -> throw new IllegalStateException("알 수 없는 영업 상태");
        };
    }

    /** 방문 상태가 없거나(NONE) 기록이 없으면 null(places-and-records "장소 응답 형식" viewer.visitStatus). */
    private static String visitStatus(String value) {
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "NONE" -> null;
            case "WANT_TO_VISIT" -> "wantToGo";
            case "VISITED" -> "visited";
            default -> throw new IllegalStateException("알 수 없는 방문 상태");
        };
    }

    public record Region(String sido, String sigungu, String eupmyeondong) {

        static Region of(String sido, String sigungu, String eupmyeondong) {
            if (sido == null && sigungu == null && eupmyeondong == null) {
                return null;
            }
            return new Region(sido, sigungu, eupmyeondong);
        }
    }

    public record Position(double latitude, double longitude) {
    }

    public record Category(String code, String name, String iconCode) {
    }

    public record Photo(String url) {
    }

    /** @param visitStatus wantToGo, visited 또는 null */
    public record Viewer(boolean savedByMe, boolean savedByFollowing, long savedProfileCount, String visitStatus) {
    }
}

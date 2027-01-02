package com.plasurf.api.place.dto;

import com.plasurf.api.place.entity.PlaceCard;
import com.plasurf.api.place.entity.PlaceDetailInfo;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/**
 * 장소 상세의 place. PlaceSummary의 공용 필드(viewer 제외)에 상세 필드를 더한다.
 * 근거: plasurf-docs design/api/openapi/member/places.yaml PlacePublicDetail, common.yaml PlacePublicFields, PlaceDescription,
 *       PublicPhoto, PlaceCategory, PlaceLabel, design/api/places-and-records.md "장소 응답 형식"
 *
 * @param photo 첫 번째 공용 사진. 없거나 사진 주소를 만들 수단이 없으면 null(PlaceSummary와 같다)
 * @param description 없으면 null
 * @param photos 순번 순서. 사진이 없거나 사진 주소를 만들 수단이 없으면 []
 * @param locationDetail 없으면 null
 */
public record PlacePublicDetail(UUID id, String name, String roadAddress, String lotAddress, PlaceSummary.Region region,
        PlaceSummary.Position position, PlaceSummary.Category primaryCategory, String businessStatus, PlaceSummary.Photo photo,
        String description, List<PlaceSummary.Photo> photos, String locationDetail, List<PlaceSummary.Category> categories,
        List<Label> labels) {

    /** @param photoUrl 공용 사진의 객체 키를 URL로 바꾼다(PlacePhotoUrls). 빈 값인 사진은 빠진다 */
    public static PlacePublicDetail of(PlaceDetailInfo info, Function<String, Optional<String>> photoUrl) {
        List<PlaceSummary.Photo> photos = info.photoStorageKeys().stream().map(photoUrl).flatMap(Optional::stream)
                .map(PlaceSummary.Photo::new).toList();
        return new PlacePublicDetail(info.id(), info.name(), info.roadAddress(), info.lotAddress(),
                PlaceSummary.Region.of(info.sido(), info.sigungu(), info.eupmyeondong()), new PlaceSummary.Position(info.latitude(), info.longitude()),
                category(info.primaryCategory()), PlaceSummary.businessStatus(info.businessStatus()), photos.isEmpty() ? null : photos.getFirst(),
                info.description(), photos, info.detailLocation(), info.categories().stream().map(PlacePublicDetail::category).toList(),
                info.labels().stream().map(label -> new Label(label.code(), label.name())).toList());
    }

    private static PlaceSummary.Category category(PlaceCard.Category category) {
        return new PlaceSummary.Category(category.code(), category.name(), category.iconCode());
    }

    public record Label(String code, String name) {
    }
}

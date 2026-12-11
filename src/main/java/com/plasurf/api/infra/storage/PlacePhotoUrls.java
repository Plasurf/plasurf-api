package com.plasurf.api.infra.storage;

import java.util.Optional;

/**
 * 공용 장소 사진의 표시용 객체 키(place_photos.storage_key)를 응답의 PublicPhoto.url로 바꾼다.
 * 근거: plasurf-docs design/data-lifecycle.md "공용 장소 사진"(공용 장소 응답에는 표시용 사진의 서명 URL을 쓴다),
 *       design/api/openapi/common.yaml PublicPhoto
 *
 * 주의: 운영용 서명 URL 구현은 아직 없다. 서명 유효시간이 미결정이라(plasurf-docs design/decisions.md "미디어와 장소 운영")
 *       버킷 연동 작업에서 만든다(2026-12-11 총괄 결정, 이슈 #52). 지금은 기준 주소에 키를 붙이는 구현(BaseUrlPlacePhotoUrls)만 있다.
 *       테스트에서 바꿔 끼울 외부 연동이라 구현이 하나여도 인터페이스로 둔다(docs/code-guide.md "분기와 인터페이스").
 */
public interface PlacePhotoUrls {

    /**
     * @param storageKey place_photos.storage_key
     * @return 브라우저가 바로 여는 절대 URL. 주소를 만들 수단이 설정되지 않았으면 빈 값이고, 응답의 photo는 null이 된다
     */
    Optional<String> urlOf(String storageKey);
}

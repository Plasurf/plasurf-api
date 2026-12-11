package com.plasurf.api.place.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.infra.storage.PlacePhotoUrls;
import com.plasurf.api.place.dto.PlaceDetailViewer;
import com.plasurf.api.place.dto.PlacePublicDetail;
import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.place.repository.PlaceDetailQuery;
import com.plasurf.api.place.repository.PlaceDetailQuery.FollowingCounts;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 장소 상세의 장소 쪽 조각(공용 정보, 회원 기준 viewer)과 장소 확인. 내 기록(myRecord)과 합치는 일은 record의 PlaceDetailService가 한다:
 * 상세 응답이 내 기록을 담는데 record가 이미 place에 의존해서, place가 record를 쓰면 패키지 순환이 생긴다(ArchitectureTest).
 * 근거: plasurf-docs design/api/places-and-records.md "장소 상세 조회", "장소 응답 형식"
 *
 * 메서드는 부르는 쪽 트랜잭션 안에서 읽는다(상세의 조각들이 같은 시점을 보도록).
 */
@Service
@RequiredArgsConstructor
public class PlaceDetailPartsService {

    private final PlaceDetailQuery placeDetailQuery;
    private final PlaceSummaryService placeSummaryService;
    private final PlacePhotoUrls placePhotoUrls;

    /** @throws ApiException 404 NOT_FOUND(장소가 없다) */
    public void requireExists(UUID placeId) {
        if (!placeDetailQuery.exists(placeId)) {
            throw new ApiException(ErrorCode.NOT_FOUND);
        }
    }

    /** @throws ApiException 404 NOT_FOUND(장소가 없다). 폐업 장소도 돌려준다 */
    public PlacePublicDetail findPublic(UUID placeId) {
        return placeDetailQuery.find(placeId).map(info -> PlacePublicDetail.of(info, placePhotoUrls::urlOf))
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    }

    /** 전제조건: 장소가 있음을 같은 트랜잭션에서 확인했다(findPublic). 저장 표시 네 필드는 목록 카드와 같은 PlaceSummary 판정이다. */
    public PlaceDetailViewer viewerOf(UUID viewerProfileId, UUID placeId) {
        PlaceSummary summary = placeSummaryService.findForViewer(viewerProfileId, List.of(placeId)).get(placeId);
        if (summary == null) {
            throw new IllegalStateException("확인한 장소의 요약을 찾지 못했다");
        }
        FollowingCounts counts = placeDetailQuery.followingCounts(viewerProfileId, placeId);
        return PlaceDetailViewer.of(summary.viewer(), counts.savedProfileCount(), counts.reviewCount());
    }
}

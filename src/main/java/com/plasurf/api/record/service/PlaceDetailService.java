package com.plasurf.api.record.service;

import com.plasurf.api.place.dto.PlacePublicDetail;
import com.plasurf.api.place.service.PlaceDetailPartsService;
import com.plasurf.api.record.dto.PlaceDetailResponse;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 장소 상세. 장소 쪽 조각(PlaceDetailPartsService)과 내 기록을 합친다. record에 두는 이유는 PlaceDetailPartsService 주석에 있다.
 * 근거: plasurf-docs design/api/places-and-records.md "장소 상세 조회", "장소 응답 형식"
 */
@Service
@RequiredArgsConstructor
public class PlaceDetailService {

    private final PlaceDetailPartsService placeDetailPartsService;
    private final MyPlaceRecordService myPlaceRecordService;

    /**
     * REPEATABLE READ인 이유: 공용 정보, 저장 표시와 지인 수, 내 기록이 같은 스냅샷을 보게 한다(홈 피드, 기록 목록과 같다).
     *
     * @param viewerProfileId 비회원이면 null
     * @throws com.plasurf.api.common.error.ApiException 404 NOT_FOUND(장소가 없다)
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PlaceDetailResponse find(UUID viewerProfileId, UUID placeId) {
        PlacePublicDetail place = placeDetailPartsService.findPublic(placeId);
        if (viewerProfileId == null) {
            return new PlaceDetailResponse(place, null, null);
        }
        return new PlaceDetailResponse(place, placeDetailPartsService.viewerOf(viewerProfileId, placeId),
                myPlaceRecordService.findView(viewerProfileId, placeId).orElse(null));
    }
}

package com.plasurf.api.place.service;

import com.plasurf.api.place.dto.MapPlacesResponse;
import com.plasurf.api.place.entity.MapArea;
import com.plasurf.api.place.entity.MapLimit;
import com.plasurf.api.place.entity.MapScope;
import com.plasurf.api.place.entity.PlaceSearchFilter;
import com.plasurf.api.place.repository.PlaceMapQuery;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/places-and-records.md "지도 안의 장소 조회" */
@Service
@RequiredArgsConstructor
public class PlaceMapService {

    private final PlaceMapQuery placeMapQuery;
    private final PlaceSummaryService placeSummaryService;

    /**
     * 상한보다 한 건 더 읽어 truncated를 정한다. REPEATABLE READ인 이유: 고른 장소와 요약이 같은 스냅샷을 보게 한다.
     *
     * @param viewerProfileId 비회원이면 null. 지인 범위는 회원만 부른다(컨트롤러가 401로 막는다)
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MapPlacesResponse find(UUID viewerProfileId, MapArea area, MapScope scope, PlaceSearchFilter filter, MapLimit limit) {
        List<UUID> ids = filter.matchesNothing() ? List.of()
                : placeMapQuery.findIds(viewerProfileId, area, scope, filter, limit.value() + 1);
        boolean truncated = ids.size() > limit.value();
        return new MapPlacesResponse(
                placeSummaryService.findInOrder(viewerProfileId, truncated ? ids.subList(0, limit.value()) : ids), truncated);
    }
}

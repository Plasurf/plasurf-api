package com.plasurf.api.place.service;

import com.plasurf.api.infra.storage.PlacePhotoUrls;
import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.place.repository.PlaceSummaryQuery;
import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 다른 목록(피드, 게시글)이 카드에 넣을 장소 요약을 현재 프로필 기준으로 만든다. 근거: plasurf-docs design/api/places-and-records.md "장소 응답 형식" */
@Service
@RequiredArgsConstructor
public class PlaceSummaryService {

    private final PlaceSummaryQuery placeSummaryQuery;
    private final PlacePhotoUrls placePhotoUrls;

    /**
     * 부르는 쪽의 트랜잭션 안에서 읽는다(목록과 같은 시점의 데이터를 보도록).
     *
     * @return 장소 ID별 요약. 없는 장소는 빠진다
     */
    public Map<UUID, PlaceSummary> findForViewer(UUID viewerProfileId, Collection<UUID> placeIds) {
        return placeSummaryQuery.findForViewer(viewerProfileId, placeIds).stream()
                .map(card -> PlaceSummary.of(card, placePhotoUrls::urlOf))
                .collect(Collectors.toMap(PlaceSummary::id, Function.identity()));
    }
}

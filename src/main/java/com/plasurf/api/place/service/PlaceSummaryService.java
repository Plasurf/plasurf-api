package com.plasurf.api.place.service;

import com.plasurf.api.infra.storage.PlacePhotoUrls;
import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.place.repository.PlaceSummaryQuery;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 목록(피드, 게시글, 검색, 지도)의 카드에 넣을 장소 요약을 만든다. 근거: plasurf-docs design/api/places-and-records.md "장소 응답 형식" */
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

    /**
     * 검색, 지도처럼 순서가 있는 목록. 한 번에 읽은 뒤 받은 ID 순서대로 놓는다. 부르는 쪽의 트랜잭션 안에서 읽는다.
     *
     * @param viewerProfileId 비회원이면 null. 그러면 회원 정보를 읽지 않고 viewer는 null이다
     * @param placeIds 같은 스냅샷에서 고른 장소
     * @throws IllegalStateException 요약이 없는 장소가 있다(대표 카테고리가 없는 데이터 불변식 위반이라 조용히 빼지 않는다)
     */
    public List<PlaceSummary> findInOrder(UUID viewerProfileId, List<UUID> placeIds) {
        Map<UUID, PlaceSummary> found = viewerProfileId == null
                ? placeSummaryQuery.findPublic(placeIds).stream()
                        .map(card -> PlaceSummary.publicOf(card, placePhotoUrls::urlOf))
                        .collect(Collectors.toMap(PlaceSummary::id, Function.identity()))
                : findForViewer(viewerProfileId, placeIds);
        return placeIds.stream().map(id -> {
            PlaceSummary summary = found.get(id);
            if (summary == null) {
                throw new IllegalStateException("장소 요약을 찾지 못했다");
            }
            return summary;
        }).toList();
    }
}

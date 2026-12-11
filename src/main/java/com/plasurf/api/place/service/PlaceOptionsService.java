package com.plasurf.api.place.service;

import com.plasurf.api.place.dto.PlaceOptionsResponse;
import com.plasurf.api.place.repository.PlaceCategoryQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/places-and-records.md "장소 분류와 저장 아이콘 조회" */
@Service
@RequiredArgsConstructor
public class PlaceOptionsService {

    private final PlaceCategoryQuery placeCategoryQuery;

    /** 회원과 비회원이 같은 응답을 받는다. 열람자 기준 값이 없다. */
    @Transactional(readOnly = true)
    public PlaceOptionsResponse find() {
        return PlaceOptionsResponse.of(placeCategoryQuery.findActive());
    }
}

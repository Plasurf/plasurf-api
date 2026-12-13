package com.plasurf.api.record.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.place.service.PlaceDetailPartsService;
import com.plasurf.api.record.entity.SaverScope;
import com.plasurf.api.record.repository.PlaceSaverQuery;
import com.plasurf.api.profile.dto.ProfilePageResponse;
import com.plasurf.api.social.entity.ListedProfile;
import com.plasurf.api.social.entity.ListedProfile.SortKey;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/places-and-records.md "장소를 저장한 프로필 조회" */
@Service
@RequiredArgsConstructor
public class PlaceSaverService {

    /** 커서의 경로 구분값. 장소 ID까지 넣어 다른 장소의 커서를 거절한다. */
    static final String ROUTE = "places/{id}/savers:";

    private final PlaceSaverQuery placeSaverQuery;
    private final PlaceDetailPartsService placeDetailPartsService;
    private final CursorCodec cursorCodec;

    /**
     * 검사 순서(limit, 조회 조건은 컨트롤러가 마쳤다): cursor(400 INVALID_CURSOR) → 장소(404).
     * 생략한 scope와 visible은 같은 조회라 커서 조건에 같은 값으로 넣는다.
     *
     * @throws ApiException 400 INVALID_CURSOR, 404 NOT_FOUND
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProfilePageResponse list(UUID viewerId, UUID placeId, SaverScope scope, String cursor, PageLimit limit) {
        CursorScope cursorScope = new CursorScope(ROUTE + placeId, Map.of("scope", scope.name()), viewerId);
        SortKey after = cursorCodec.decode(cursor, cursorScope, SortKey.class).orElse(null);
        placeDetailPartsService.requireExists(placeId);
        CursorPage<ListedProfile> page = CursorPage.of(placeSaverQuery.findPage(viewerId, placeId, scope, after, limit.fetchSize()), limit,
                last -> cursorCodec.encode(cursorScope, last.sortKey()));
        return ProfilePageResponse.of(page.map(ListedProfile::toRef));
    }
}

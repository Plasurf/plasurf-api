package com.plasurf.api.record.service;

import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.place.entity.PlaceNameTerm;
import com.plasurf.api.place.service.PlaceSummaryService;
import com.plasurf.api.profile.service.ProfileViewService;
import com.plasurf.api.record.dto.ProfileSavedPlacePageResponse;
import com.plasurf.api.record.dto.ProfileSavedPlacePageResponse.Item;
import com.plasurf.api.record.entity.MyPlaceRecord.SortKey;
import com.plasurf.api.record.entity.SavedPlace;
import com.plasurf.api.record.repository.ProfileSavedPlaceQuery;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 근거: plasurf-docs design/api/profiles.md "프로필이 저장한 장소 조회", design/api/README.md "페이지 조회" */
@Service
@RequiredArgsConstructor
public class ProfileSavedPlacesService {

    /** 커서의 경로 구분값. 프로필 ID까지 넣어 다른 프로필의 커서를 거절한다. */
    static final String ROUTE = "profiles/{id}/saved-places:";

    private final ProfileSavedPlaceQuery profileSavedPlaceQuery;
    private final ProfileViewService profileViewService;
    private final PlaceSummaryService placeSummaryService;
    private final CursorCodec cursorCodec;

    /**
     * 검사 순서(limit, q는 컨트롤러가 마쳤다): cursor(400 INVALID_CURSOR) → 프로필(404) → 목록 열람 권한(403).
     * REPEATABLE READ인 이유: 권한 확인, 목록, 장소 요약이 같은 스냅샷을 보게 한다.
     *
     * @param placeName 정리한 장소명 검색어. 조건이 없으면 null
     * @throws com.plasurf.api.common.error.ApiException 400 INVALID_CURSOR, 403 FORBIDDEN, 404 NOT_FOUND
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ProfileSavedPlacePageResponse list(UUID viewerId, UUID targetId, String placeName, String cursor, PageLimit limit) {
        Map<String, String> conditions = placeName == null ? Map.of() : Map.of(PlaceNameTerm.CURSOR_CONDITION, placeName);
        CursorScope scope = new CursorScope(ROUTE + targetId, conditions, viewerId);
        SortKey after = cursorCodec.decode(cursor, scope, SortKey.class).orElse(null);
        profileViewService.requireListAccess(viewerId, targetId);
        CursorPage<SavedPlace> page = CursorPage.of(
                profileSavedPlaceQuery.findPage(viewerId, targetId, placeName, after, limit.fetchSize()), limit,
                last -> cursorCodec.encode(scope, last.sortKey()));

        Map<UUID, PlaceSummary> places = placeSummaryService.findForViewer(viewerId,
                page.items().stream().map(SavedPlace::placeId).toList());
        CursorPage<Item> items = page.map(saved -> item(saved, places.get(saved.placeId())));
        return new ProfileSavedPlacePageResponse(items.items(), items.nextCursor());
    }

    /** 같은 스냅샷의 목록에 나온 장소라 요약이 있어야 한다. 없으면 데이터 불변식이 깨진 것이라 조용히 빼지 않는다. */
    private static Item item(SavedPlace saved, PlaceSummary place) {
        if (place == null) {
            throw new IllegalStateException("저장한 장소의 요약을 찾지 못했다");
        }
        return new Item(place, saved.effectiveIconCode(place.primaryCategory().iconCode()));
    }
}

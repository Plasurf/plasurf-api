package com.plasurf.api.record.service;

import com.plasurf.api.place.service.PlaceDetailPartsService;
import com.plasurf.api.record.dto.OwnReviewView;
import com.plasurf.api.record.dto.PlaceRecordView;
import com.plasurf.api.record.entity.MyPlaceRecord;
import com.plasurf.api.record.entity.ReviewContent;
import com.plasurf.api.record.repository.MyPlaceRecordQuery;
import com.plasurf.api.record.repository.ReviewContentQuery;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 장소 하나의 내 기록 조회. 근거: plasurf-docs design/api/places-and-records.md "내 장소 기록 조회", "장소 기록과 대표 리뷰 응답 형식" */
@Service
@RequiredArgsConstructor
public class MyPlaceRecordService {

    private final MyPlaceRecordQuery myPlaceRecordQuery;
    private final ReviewContentQuery reviewContentQuery;
    private final PlaceDetailPartsService placeDetailPartsService;

    /**
     * 장소가 있으면 내 기록을, 기록이 없으면 기본값을 돌려준다. 조회로 기록을 만들지 않는다.
     *
     * @throws com.plasurf.api.common.error.ApiException 404 NOT_FOUND(장소가 없다)
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PlaceRecordView find(UUID profileId, UUID placeId) {
        placeDetailPartsService.requireExists(placeId);
        return findView(profileId, placeId).orElseGet(() -> PlaceRecordView.empty(placeId));
    }

    /**
     * 부르는 쪽 트랜잭션 안에서 읽는다(장소 상세, 기록 변경 뒤의 응답).
     *
     * 대표 리뷰는 ReviewContentQuery.findVisibilityChecked로 읽는다. 작성자는 공개 범위와 노출 제한에 관계없이 자기 리뷰를 보므로
     * 열람 판정을 통과한 것과 같다(MyPlaceRecordsService.list와 같은 이유). 노출 제한은 restricted로 알려 준다.
     *
     * @return 기록이 없으면 빈 값
     */
    public Optional<PlaceRecordView> findView(UUID profileId, UUID placeId) {
        return myPlaceRecordQuery.findOne(profileId, placeId).map(this::view);
    }

    private PlaceRecordView view(MyPlaceRecord record) {
        if (record.reviewId() == null) {
            return PlaceRecordView.of(record, null);
        }
        ReviewContent review = reviewContentQuery.findVisibilityChecked(List.of(record.reviewId())).get(record.reviewId());
        if (review == null) {
            throw new IllegalStateException("같은 트랜잭션에서 읽은 기록의 대표 리뷰를 찾지 못했다");
        }
        return PlaceRecordView.of(record, OwnReviewView.of(review, record.reviewRestricted()));
    }
}

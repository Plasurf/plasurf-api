package com.plasurf.api.record.entity;

import com.plasurf.api.profile.entity.Author;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * 현재 대표 리뷰 하나의 내용. 근거: plasurf-docs design/data-model.md profile_places, profile_place_photos
 *
 * @param id profile_places.review_id
 * @param rating 1~5, 0.5 단위. 없으면 null
 * @param text 본문이 없으면 null
 * @param version profile_places.review_version
 * @param updatedAt 작성 또는 마지막 내용 수정 시각(피드 정렬 시각)
 * @param photoMediaIds 표시 순서대로
 */
public record ReviewContent(UUID id, UUID placeId, Author author, BigDecimal rating, String text, long version, Instant createdAt,
        Instant updatedAt, List<UUID> photoMediaIds) {
}

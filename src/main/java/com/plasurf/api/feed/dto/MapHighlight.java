package com.plasurf.api.feed.dto;

import com.plasurf.api.place.dto.PlaceSummary;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * 지도에 표시할 하이라이트 하나. 종류마다 필드가 달라 record를 나눴다(없는 필드는 응답에 나오지 않는다).
 * 근거: plasurf-docs design/api/openapi/member/posts-and-feeds.yaml MapHighlight
 */
public sealed interface MapHighlight {

    String kind();

    PlaceSummary place();

    record New(String kind, PlaceSummary place, UUID reviewId, Instant reviewCreatedAt) implements MapHighlight {
        public New(PlaceSummary place, UUID reviewId, Instant reviewCreatedAt) {
            this("new", place, reviewId, reviewCreatedAt);
        }
    }

    record Open(String kind, PlaceSummary place, LocalDate openedOn) implements MapHighlight {
        public Open(PlaceSummary place, LocalDate openedOn) {
            this("open", place, openedOn);
        }
    }

    record Hot(String kind, PlaceSummary place, long weeklySaves) implements MapHighlight {
        public Hot(PlaceSummary place, long weeklySaves) {
            this("hot", place, weeklySaves);
        }
    }
}

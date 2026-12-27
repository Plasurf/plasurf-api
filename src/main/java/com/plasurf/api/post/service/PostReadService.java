package com.plasurf.api.post.service;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.page.CursorCodec;
import com.plasurf.api.common.page.CursorPage;
import com.plasurf.api.common.page.CursorScope;
import com.plasurf.api.common.page.PageLimit;
import com.plasurf.api.infra.storage.MemberImageUrls;
import com.plasurf.api.place.dto.PlaceSummary;
import com.plasurf.api.place.service.PlaceDetailPartsService;
import com.plasurf.api.place.service.PlaceSummaryService;
import com.plasurf.api.post.dto.PostPageResponse;
import com.plasurf.api.post.dto.PostView;
import com.plasurf.api.post.entity.PostContent;
import com.plasurf.api.post.entity.PostSortKey;
import com.plasurf.api.post.entity.ReadablePost;
import com.plasurf.api.post.repository.PostContentQuery;
import com.plasurf.api.post.repository.PostReadQuery;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 게시글 읽기. 근거: plasurf-docs design/api/feed-and-posts.md "게시글 상세 조회", "장소 게시글 목록 조회"
 *
 * 열람 판정(PostReadQuery), 내용(PostContentQuery), 장소 요약을 한 스냅샷(REPEATABLE_READ)에서 읽어, 사이에 바뀌거나 지워진 글이
 * 응답에 섞이지 않게 한다.
 */
@Service
@RequiredArgsConstructor
public class PostReadService {

    /** 커서의 경로 구분값. 장소 ID까지 넣어 다른 장소의 커서를 거절한다. */
    static final String PLACE_ROUTE = "places/{id}/posts:";

    private final PostReadQuery postReadQuery;
    private final PostContentQuery postContentQuery;
    private final PlaceSummaryService placeSummaryService;
    private final PlaceDetailPartsService placeDetailPartsService;
    private final CursorCodec cursorCodec;
    private final MemberImageUrls memberImageUrls;

    /** @throws ApiException 404 NOT_FOUND(없음, 삭제, 현재 프로필이 읽을 수 없음) */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PostView find(UUID viewerId, UUID postId) {
        return findIfReadable(viewerId, postId).orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
    }

    /** @return 없거나 현재 프로필이 읽을 수 없으면 빈 값. 글이 없는 것이 404가 아닌 다른 오류인 쓰기(PostWriteService)가 쓴다 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Optional<PostView> findIfReadable(UUID viewerId, UUID postId) {
        return postReadQuery.findById(viewerId, postId).map(post -> views(viewerId, List.of(post)).getFirst());
    }

    /**
     * 검사 순서(limit는 컨트롤러가 마쳤다): cursor(400 INVALID_CURSOR) → 장소(404). 폐업 장소도 돌려준다.
     *
     * @throws ApiException 400 INVALID_CURSOR, 404 NOT_FOUND(장소가 없다)
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PostPageResponse listByPlace(UUID viewerId, UUID placeId, String cursor, PageLimit limit) {
        CursorScope scope = CursorScope.of(PLACE_ROUTE + placeId, viewerId);
        PostSortKey after = cursorCodec.decode(cursor, scope, PostSortKey.class).orElse(null);
        placeDetailPartsService.requireExists(placeId);
        CursorPage<ReadablePost> page = CursorPage.of(postReadQuery.findByPlace(viewerId, placeId, after, limit.fetchSize()), limit,
                last -> cursorCodec.encode(scope, last.key()));
        return new PostPageResponse(views(viewerId, page.items()), page.nextCursor());
    }

    /**
     * @return 게시글에 붙은 사진의 서명 주소
     * @throws ApiException 404 NOT_FOUND(글을 읽을 수 없거나 이 글에 붙은 READY 사진이 아님), 503 SERVICE_UNAVAILABLE(서명 설정 없음)
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String photoUrl(UUID viewerId, UUID postId, UUID mediaId) {
        String key = postReadQuery.findById(viewerId, postId)
                .flatMap(post -> postContentQuery.findVisibilityCheckedPhotoKey(post.key().id(), mediaId))
                .orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
        return memberImageUrls.download(key).orElseThrow(() -> new ApiException(ErrorCode.SERVICE_UNAVAILABLE));
    }

    /** 판정한 순서대로 내용과 장소 요약을 붙인다. 글마다 쿼리를 보내지 않고 ID로 모아 한 번씩 읽는다. */
    private List<PostView> views(UUID viewerId, List<ReadablePost> posts) {
        Map<UUID, PostContent> contents = postContentQuery.findVisibilityChecked(posts.stream().map(post -> post.key().id()).toList());
        Set<UUID> placeIds = new HashSet<>();
        contents.values().forEach(content -> placeIds.add(content.placeId()));
        Map<UUID, PlaceSummary> places = placeSummaryService.findForViewer(viewerId, placeIds);
        return posts.stream().map(post -> {
            PostContent content = require(contents.get(post.key().id()));
            return PostView.of(content, require(places.get(content.placeId())), post.restricted());
        }).toList();
    }

    /** 같은 스냅샷에서 판정한 글이라 내용과 장소가 있어야 한다. 없으면 데이터 불변식이 깨진 것이라 조용히 빼지 않는다. */
    private static <T> T require(T value) {
        if (value == null) {
            throw new IllegalStateException("판정한 게시글의 내용이나 장소를 찾지 못했다");
        }
        return value;
    }
}

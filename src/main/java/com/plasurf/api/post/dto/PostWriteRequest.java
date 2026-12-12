package com.plasurf.api.post.dto;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import com.plasurf.api.common.json.FieldChange;
import com.plasurf.api.common.json.JsonBody;
import com.plasurf.api.common.text.InputText;
import com.plasurf.api.post.entity.PostDraft;
import com.plasurf.api.post.entity.PostPatch;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * 게시글 작성과 수정 요청을 읽어 형식과 값 범위를 검사한다. 오류는 모두 400 VALIDATION_FAILED다. 내용이 비었는지(POST_EMPTY)는 뒤 단계라
 * 여기서 보지 않는다.
 * 근거: plasurf-docs design/api/feed-and-posts.md "장소 게시글 작성", "게시글 수정", "게시글 응답 형식"(한도와 검사 순서),
 *       design/api/README.md "오류와 재시도"(작성 키), openapi member/posts-and-feeds.yaml PostCreate, PostUpdate
 */
public final class PostWriteRequest {

    static final String KEY_HEADER = "Idempotency-Key";
    /** 근거: plasurf-docs design/api/README.md "오류와 재시도"(키는 1~255자 문자열) */
    static final int KEY_MAX_LENGTH = 255;
    /** 근거: plasurf-docs design/api/feed-and-posts.md "게시글 응답 형식", data-model posts.body */
    static final int TEXT_MAX_LENGTH = 2_000;
    /** 근거: 같은 절의 "사진 10장", data-model post_photos.position 1~10 */
    static final int PHOTOS_MAX = 10;

    private static final Set<String> FIELDS = Set.of("text", "photoIds");

    private PostWriteRequest() {
    }

    /**
     * 작성 키. 헤더가 없거나, 비었거나, 길거나, 여러 번 보냈으면 400이다.
     * @RequestHeader로 받지 않는 이유: 여러 번 보낸 값을 Spring이 쉼표로 이어 붙여, 어느 값과도 다른 키로 글을 만든다.
     */
    public static String key(HttpServletRequest request) {
        List<String> values = Collections.list(request.getHeaders(KEY_HEADER));
        if (values.size() != 1) {
            throw invalid();
        }
        String key = values.getFirst();
        if (key.isEmpty() || key.codePointCount(0, key.length()) > KEY_MAX_LENGTH) {
            throw invalid();
        }
        return key;
    }

    /**
     * 작성 본문. 보내지 않은 필드는 없음이다. 정하지 않은 필드는 무시한다: 문서는 수정에서만 거절하고, PostCreate 스키마는 막지 않는다.
     */
    public static PostDraft parseCreate(JsonMapper mapper, byte[] body) {
        JsonNode root = JsonBody.object(JsonBody.read(mapper, body));
        return new PostDraft(root.has("text") ? text(root) : null, root.has("photoIds") ? photoIds(root) : List.of());
    }

    /** 수정 본문. 빈 객체와 정하지 않은 필드(장소 포함)는 400이다. */
    public static PostPatch parseUpdate(JsonMapper mapper, byte[] body) {
        JsonNode root = JsonBody.object(JsonBody.read(mapper, body), FIELDS);
        if (root.isEmpty()) {
            throw invalid();
        }
        return new PostPatch(root.has("text") ? new FieldChange<>(text(root)) : null,
                root.has("photoIds") ? new FieldChange<>(photoIds(root)) : null);
    }

    private static String text(JsonNode root) {
        return InputText.optional(JsonBody.nullableString(root.get("text")), TEXT_MAX_LENGTH);
    }

    private static List<UUID> photoIds(JsonNode root) {
        return JsonBody.uuids(root.get("photoIds"), PHOTOS_MAX);
    }

    private static ApiException invalid() {
        return new ApiException(ErrorCode.VALIDATION_FAILED);
    }
}

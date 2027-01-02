package com.plasurf.api.post.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.UUID;

/**
 * 작성자가 바꿀 수 있는 게시글 내용(본문과 사진 순서). 값이 같으면 equals가 참이고, 부르는 쪽은 이것으로 실제 변경이 있었는지 본다.
 * 근거: plasurf-docs design/api/feed-and-posts.md "장소 게시글 작성", "게시글 수정", design/data-model.md posts, post_photos
 *
 * @param text 공통 입력 처리를 마친 값. 본문이 없으면 null
 * @param photoIds 표시 순서대로. 없으면 빈 목록
 */
public record PostDraft(String text, List<UUID> photoIds) {

    public PostDraft {
        photoIds = List.copyOf(photoIds);
    }

    /** @throws ApiException 400 POST_EMPTY(본문도 사진도 없다) */
    public void requireContent() {
        if (text == null && photoIds.isEmpty()) {
            throw new ApiException(ErrorCode.POST_EMPTY);
        }
    }

    /** 보낸 필드만 바꾼 내용. 비었는지는 보지 않는다(requireContent). */
    public PostDraft apply(PostPatch patch) {
        return new PostDraft(patch.text() == null ? text : patch.text().value(),
                patch.photoIds() == null ? photoIds : patch.photoIds().value());
    }

    /** 이 내용에서 다음 내용으로 갈 때 연결이 끊기는 사진 */
    public List<UUID> photosRemovedBy(PostDraft next) {
        return photoIds.stream().filter(id -> !next.photoIds.contains(id)).toList();
    }

    /**
     * 같은 작성 키의 재시도가 같은 요청인지 비교하는 값. 장소 ID, 정규화한 본문, 사진 ID 순서로 만든 SHA-256이다.
     * 근거: plasurf-docs design/api/README.md "오류와 재시도"(비교 순서), design/data-model.md post_creation_keys.request_digest.
     * 본문 앞에 길이를 넣는다. 넣지 않으면 본문 끝과 사진 ID의 경계가 없어, 서로 다른 요청이 같은 바이트가 될 수 있다.
     * 주의: 저장된 값과 비교하므로 만드는 방식을 바꾸면 24시간 안의 재시도가 409 IDEMPOTENCY_KEY_CONFLICT가 된다.
     */
    public byte[] digest(UUID placeId) {
        byte[] body = text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8);
        ByteBuffer bytes = ByteBuffer.allocate(16 + Integer.BYTES + body.length + 16 * photoIds.size());
        put(bytes, placeId);
        bytes.putInt(body.length).put(body);
        photoIds.forEach(id -> put(bytes, id));
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes.array());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256이 없는 실행 환경이다", e);
        }
    }

    private static void put(ByteBuffer bytes, UUID id) {
        bytes.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
    }
}

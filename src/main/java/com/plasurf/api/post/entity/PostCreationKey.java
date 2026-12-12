package com.plasurf.api.post.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.security.MessageDigest;
import java.util.UUID;

/**
 * 아직 만료되지 않은 작성 키의 처리 결과. 근거: plasurf-docs design/data-model.md post_creation_keys
 *
 * @param postId 생성한 게시글. 글을 지워도 키가 만료될 때까지 남는다
 */
public record PostCreationKey(byte[] requestDigest, UUID postId) {

    /** @throws ApiException 409 IDEMPOTENCY_KEY_CONFLICT(같은 키에 장소나 내용이 다르다) */
    public void requireSameRequest(byte[] digest) {
        if (!MessageDigest.isEqual(requestDigest, digest)) {
            throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_CONFLICT);
        }
    }
}

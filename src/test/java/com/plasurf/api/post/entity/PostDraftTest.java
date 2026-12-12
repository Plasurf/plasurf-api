package com.plasurf.api.post.entity;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 기준: plasurf-docs design/api/README.md "오류와 재시도"(장소 ID, 정규화한 본문, 사진 ID 순서로 비교), data-model post_creation_keys */
@DisplayName("게시글 내용")
class PostDraftTest {

    private static final UUID PLACE = new UUID(1, 1);
    private static final UUID A = new UUID(2, 1);
    private static final UUID B = new UUID(2, 2);

    @Test
    @DisplayName("장소, 본문, 사진, 사진 순서가 모두 같을 때만 비교값이 같다")
    void digestComparesWholeRequest() {
        byte[] digest = new PostDraft("본문", List.of(A, B)).digest(PLACE);

        assertThat(new PostDraft("본문", List.of(A, B)).digest(PLACE)).isEqualTo(digest).hasSize(32);
        assertThat(new PostDraft("본문", List.of(A, B)).digest(new UUID(1, 2))).isNotEqualTo(digest);
        assertThat(new PostDraft("본문!", List.of(A, B)).digest(PLACE)).isNotEqualTo(digest);
        assertThat(new PostDraft("본문", List.of(B, A)).digest(PLACE)).isNotEqualTo(digest);
        assertThat(new PostDraft("본문", List.of(A)).digest(PLACE)).isNotEqualTo(digest);
    }

    /** 가설: 본문 길이를 넣지 않으면, 본문이 사진 ID의 16바이트로 끝나는 글과 그 사진을 붙인 글의 바이트가 같아진다. */
    @Test
    @DisplayName("본문 끝이 사진 ID와 같은 바이트여도 사진을 붙인 글과 비교값이 다르다")
    void digestSeparatesTextFromPhotos() {
        UUID ascii = new UUID(0x6161616161616161L, 0x6262626262626262L);
        String sameBytes = new String(ByteBuffer.allocate(16).putLong(ascii.getMostSignificantBits()).putLong(ascii.getLeastSignificantBits())
                .array(), StandardCharsets.UTF_8);

        assertThat(new PostDraft("글" + sameBytes, List.of()).digest(PLACE)).isNotEqualTo(new PostDraft("글", List.of(ascii)).digest(PLACE));
    }
}

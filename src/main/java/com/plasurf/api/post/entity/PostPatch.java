package com.plasurf.api.post.entity;

import com.plasurf.api.common.json.FieldChange;
import java.util.List;
import java.util.UUID;

/**
 * 형식과 값 범위 검사를 마친 게시글 수정 요청(PostWriteRequest.parseUpdate가 만든다). 보내지 않은 필드는 null이고 유지한다.
 * 근거: plasurf-docs design/api/feed-and-posts.md "게시글 수정"
 *
 * @param text 공통 입력 처리를 마친 값. 비었거나 null을 보냈으면 value가 null(본문을 지운다)
 * @param photoIds 순서 그대로, 중복 없음, 최대 10개. 빈 목록이면 사진을 모두 뺀다
 */
public record PostPatch(FieldChange<String> text, FieldChange<List<UUID>> photoIds) {
}

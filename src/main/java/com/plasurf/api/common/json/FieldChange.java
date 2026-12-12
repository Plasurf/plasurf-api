package com.plasurf.api.common.json;

/**
 * 부분 변경 요청의 필드 하나. 필드를 보내지 않았으면 FieldChange 자체가 null이고, 보낸 값이 null이면 value가 null이다.
 * Optional로 두지 않는 이유: "보내지 않음"과 "null로 지움"을 나눠야 한다(plasurf-docs design/api/places-and-records.md "변경 요청 필드",
 * design/api/feed-and-posts.md "게시글 수정").
 */
public record FieldChange<T>(T value) {
}

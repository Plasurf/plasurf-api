package com.plasurf.api.report.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.Map;

/**
 * 잠근 채 읽은 신고 대상의 현재 버전과 내용.
 *
 * @param content 스냅샷에 담을 유형별 내용. 키는 관리자 응답 ReportSnapshot.content와 같고, 없는 값도 null로 담는다
 *                (plasurf-docs openapi admin/moderation.yaml)
 */
public record ReportedContent(long version, Map<String, Object> content, boolean hasPhotos) {

    /** @throws ApiException 409 REPORT_CONTENT_CHANGED(신고자가 확인한 버전이 지금 버전이 아니다) */
    public void requireVersion(String confirmed) {
        if (!Long.toString(version).equals(confirmed)) {
            throw new ApiException(ErrorCode.REPORT_CONTENT_CHANGED);
        }
    }

    /**
     * 임시 거절이다. 이미지 작업 때 사진을 관리자 전용 위치로 복사해 증빙에 담는 것으로 바꾼다(2026-12-21 사용자 결정, 이슈 #97).
     * 이유: 신고는 사진 사본까지 남겨야 하는데(data-lifecycle.md "신고 접수와 증빙 정리" 2단계) 이 레포에 객체를 복사하는 코드가 아직 없다.
     *   사진을 뺀 증빙을 남기면 같은 버전의 스냅샷을 고치지 않으므로 나중에 채울 수 없다. 업로드한 이미지를 ready로 바꾸는 처리기도 아직 없어
     *   지금은 이런 대상이 생기지 않는다.
     *
     * @throws ApiException 503 SERVICE_UNAVAILABLE
     */
    public void requireNoPhotos() {
        if (hasPhotos) {
            throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
        }
    }

    /** 증빙 원문은 로그에 남기지 않는 값이라 뺀다(docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "ReportedContent[version=" + version + "]";
    }
}

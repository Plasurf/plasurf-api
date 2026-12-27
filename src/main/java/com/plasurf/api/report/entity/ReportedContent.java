package com.plasurf.api.report.entity;

import com.plasurf.api.common.error.ApiException;
import com.plasurf.api.common.error.ErrorCode;
import java.util.List;
import java.util.Map;

/**
 * 잠근 채 읽은 신고 대상의 현재 버전과 내용.
 *
 * @param content 스냅샷에 담을 유형별 내용. 키는 관리자 응답 ReportSnapshot.content와 같고, 없는 값도 null로 담는다
 *                (plasurf-docs openapi admin/moderation.yaml)
 * @param photoKeys 사진의 media.storage_key. 표시 순서대로이고 없으면 빈 목록이다
 */
public record ReportedContent(long version, Map<String, Object> content, List<String> photoKeys) {

    /** @throws ApiException 409 REPORT_CONTENT_CHANGED(신고자가 확인한 버전이 지금 버전이 아니다) */
    public void requireVersion(String confirmed) {
        if (!Long.toString(version).equals(confirmed)) {
            throw new ApiException(ErrorCode.REPORT_CONTENT_CHANGED);
        }
    }

    /** 증빙 원문은 로그에 남기지 않는 값이라 뺀다(docs/code-guide.md "9. 로그"). */
    @Override
    public String toString() {
        return "ReportedContent[version=" + version + "]";
    }
}

package com.plasurf.api.report.repository;

import com.plasurf.api.report.entity.ReportTargetType;
import com.plasurf.api.report.entity.ReportedContent;
import java.util.Optional;
import java.util.UUID;

/**
 * 신고 대상 종류마다 다른 읽기. 종류가 열람 판정, 소유자, 내용 세 곳에서 갈려 구현 클래스로 나눴다(docs/code-guide.md "5. 분기와 인터페이스").
 * 근거: plasurf-docs design/data-model.md report_snapshots(유형별 대상 ID, 버전, 스냅샷에 담을 값)
 */
public interface ReportTargetReader {

    ReportTargetType type();

    /** 지금 볼 수 있는가. 그 대상의 조회 API와 같은 쿼리로 판정한다. 없는 대상도 거짓이다. */
    boolean isVisible(UUID viewerId, UUID targetId);

    /** 대상의 소유 프로필. 대상이 있는 동안 바뀌지 않는다. */
    Optional<UUID> findOwnerProfile(UUID targetId);

    /**
     * 대상 행을 FOR SHARE로 잠그고 버전과 내용을 읽는다. 작성자의 수정과 삭제(FOR UPDATE, FOR NO KEY UPDATE)는 커밋까지 기다리고, 다른 신고는
     * 막지 않는다. 사진은 잠근 뒤 다른 문장으로 읽는다. 한 문장으로 읽으면 잠금을 기다린 경우 본문은 새 값, 사진은 기다리기 전 값이 섞인다.
     */
    Optional<ReportedContent> lock(UUID targetId);
}

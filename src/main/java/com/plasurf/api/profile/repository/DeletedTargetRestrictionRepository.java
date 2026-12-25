package com.plasurf.api.profile.repository;

import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 영구 삭제한 대상의 진행 중인 노출 제한을 종료한다. 회원 계정은 moderation_actions를 읽기만 해서 DB 함수로만 끝낼 수 있다.
 * 근거: plasurf-docs design/data-model.md moderation_actions, infrastructure/postgresql.md "접근과 권한"
 *
 * 주의: 대상을 지운 뒤 같은 트랜잭션에서 부른다(프로필은 상태가 DELETED가 된 뒤). 대상이 남아 있으면 함수가 오류를 던진다.
 * 오류는 잡지 않는다. 지우는 순서가 틀렸다는 뜻이라 삭제까지 롤백돼야 한다.
 */
@Repository
@RequiredArgsConstructor
public class DeletedTargetRestrictionRepository {

    private static final String END = "SELECT end_deleted_target_restriction(?, ?)";
    /** 게시글과 리뷰를 지운 뒤에는 ID를 알 수 없어, 제한 행의 subject_profile_id로 찾는다. */
    private static final String END_ALL_OF = "SELECT end_deleted_target_restriction(target_type, target_id) FROM moderation_actions "
            + "WHERE subject_profile_id = ? AND action_type = 'RESTRICT_VISIBILITY' AND ended_at IS NULL";

    private final JdbcTemplate jdbc;

    public void end(VisibleProfileSql.Target target, UUID targetId) {
        jdbc.queryForObject(END, Boolean.class, target.name(), targetId);
    }

    /** 프로필과 그 프로필의 게시글, 대표 리뷰에 걸린 제한을 모두 종료한다. */
    public void endAllOf(UUID profileId) {
        jdbc.queryForList(END_ALL_OF, Boolean.class, profileId);
    }
}

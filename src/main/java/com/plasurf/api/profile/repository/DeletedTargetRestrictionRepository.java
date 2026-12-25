package com.plasurf.api.profile.repository;

import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 영구 삭제한 대상의 진행 중인 노출 제한을 종료한다. 회원 계정은 moderation_actions를 읽기만 해서 DB 함수로만 끝낼 수 있다.
 * 근거: plasurf-docs design/data-model.md moderation_actions, infrastructure/postgresql.md "접근과 권한"
 *
 * 주의: 대상을 지운 뒤 같은 트랜잭션에서 부른다. 대상이 남아 있으면 함수가 오류를 던진다.
 * 오류는 잡지 않는다. 지우는 순서가 틀렸다는 뜻이라 삭제까지 롤백돼야 한다.
 */
@Repository
@RequiredArgsConstructor
public class DeletedTargetRestrictionRepository {

    private static final String END = "SELECT end_deleted_target_restriction(?, ?)";

    private final JdbcTemplate jdbc;

    public void end(VisibleProfileSql.Target target, UUID targetId) {
        jdbc.queryForObject(END, Boolean.class, target.name(), targetId);
    }
}

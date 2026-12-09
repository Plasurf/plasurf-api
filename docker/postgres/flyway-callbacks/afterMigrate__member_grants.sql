-- 회원 백엔드 계정(plasurf_member)의 테이블 권한. 로컬과 테스트 전용 임시 정의다.
-- 스키마를 바꾸지 않으므로 마이그레이션 파일이 아니다. Flyway가 migrate가 끝날 때마다 migrate 계정(테이블 소유자)으로 실행한다.
-- 임시: plasurf-infra에 역할별 권한이 생기면 이 파일을 지우고 그쪽을 따른다.
--
-- 쓰기 범위 근거: plasurf-docs infrastructure/postgresql.md "접근과 권한"의 회원 백엔드 행
--   "회원 계정·프로필·인증, 장소 기록·게시글·미디어, 소셜 관계·알림, 신고·스냅샷,
--    담당 파일 삭제 작업 등록, 감사 이벤트 기록"
-- 읽기 범위는 문서에 없다. 관리자 테이블 5개(관리자 인증 정보)만 빼고 읽을 수 있게 둔다.
-- 흉내 내지 않은 것:
--   login_throttles 행 수준 보안(MEMBER 행만): plasurf-infra에 아직 없다. 지금은 테이블 전체에 쓸 수 있다.
--   영구 삭제 대상의 제한 종료 DB 함수 실행 권한: plasurf-infra에 함수가 아직 없다.
--
-- 매번 모두 거두고 다시 준다. 새 테이블은 여기 적기 전까지 회원 계정이 읽지도 쓰지도 못한다.

REVOKE ALL ON ALL TABLES IN SCHEMA public FROM plasurf_member;

-- 읽기와 쓰기: 회원 백엔드가 쓰는 테이블
GRANT SELECT, INSERT, UPDATE, DELETE ON
    -- 회원 계정, 프로필, 인증 (V1)
    accounts, profiles, profile_username_reservations, signup_sessions, account_consents,
    password_credentials, oauth_identities, member_oauth_requests, member_sessions,
    member_refresh_tokens, email_verifications, login_throttles,
    -- 장소 기록, 게시글, 미디어 (V3)
    profile_places, posts, post_creation_keys, media, profile_place_photos, post_photos,
    -- 소셜 관계, 알림 (V4)
    follows, follow_requests, profile_blocks, notifications,
    -- 신고, 스냅샷 (V5)
    reports, report_snapshots
TO plasurf_member;

-- 읽기와 등록: 담당 파일 삭제 작업 등록, 감사 이벤트 기록 (V6). 상태 갱신은 worker 몫이라 UPDATE, DELETE는 주지 않는다.
GRANT SELECT, INSERT ON media_deletion_jobs, audit_outbox TO plasurf_member;

-- 읽기만: 동의 문서 버전, 장소와 분류(관리자 백엔드가 씀), 노출 제한(관리자 백엔드가 씀), 계정 파기 작업(worker가 씀)
GRANT SELECT ON
    consent_document_versions,
    places, place_photos, place_photo_uploads, place_categories, place_category_assignments,
    place_labels, place_label_assignments, place_external_ids, place_category_mappings,
    moderation_actions, moderation_action_reports,
    account_purge_jobs
TO plasurf_member;

-- 권한 없음: admin_accounts, admin_roles, admin_role_assignments, admin_account_tokens, admin_sessions, flyway_schema_history

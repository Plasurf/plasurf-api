#!/bin/bash
# 로컬과 테스트 DB에 계정 두 개를 만든다. postgres 이미지가 데이터 폴더를 처음 만들 때 슈퍼유저로 한 번 실행한다.
#   plasurf_migrate: 스키마 변경 전용. 운영의 migrate Job 계정을 흉내 낸다. DB 소유자라서 public 스키마에 테이블을 만든다.
#   plasurf_member:  앱(회원 백엔드)이 접속하는 계정. 테이블 권한은 마이그레이션 뒤 flyway-callbacks의 SQL이 준다.
# 근거: plasurf-docs infrastructure/postgresql.md "접근과 권한" ("스키마 변경 권한은 migrate Job 전용 계정에 둔다")
# 임시: plasurf-infra에 역할 정의가 생기면 그쪽으로 바꾼다. 쓰는 곳: docker-compose.yml, src/test/.../PostgresTestDatabase
set -euo pipefail

: "${PLASURF_MIGRATE_PASSWORD:?PLASURF_MIGRATE_PASSWORD가 필요하다}"
: "${PLASURF_MEMBER_PASSWORD:?PLASURF_MEMBER_PASSWORD가 필요하다}"

psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  -v migrate_password="$PLASURF_MIGRATE_PASSWORD" \
  -v member_password="$PLASURF_MEMBER_PASSWORD" <<'SQL'
CREATE ROLE plasurf_migrate LOGIN PASSWORD :'migrate_password';
CREATE ROLE plasurf_member LOGIN PASSWORD :'member_password';
-- PostgreSQL 15부터 public 스키마의 소유자는 DB 소유자(pg_database_owner)다.
-- DB 소유자를 migrate 계정으로 바꿔야 그 계정이 public에 테이블을 만들 수 있다.
SELECT format('ALTER DATABASE %I OWNER TO plasurf_migrate', current_database()) \gexec
SQL

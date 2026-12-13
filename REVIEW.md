# REVIEW.md

이 저장소의 PR을 리뷰할 때 지킬 규칙이다. PR Review Lite의 Codex 리뷰는 기본 브랜치(dev)의 이 파일을 읽고, 규칙을 쓴 지적에 `[R-01]`처럼 ID를 붙인다. 사람 리뷰와 Claude Code의 `pr-review` 스킬도 같은 규칙을 쓴다.

규칙은 이미 문서로 정한 것만 적는다. 새 규칙이 필요하면 근거 문서를 먼저 고치고 여기에 옮긴다.

리뷰 순서: 의도 → 필요성(꼭 고칠 것, 덜 급한 것) → 설계 → 코드 → 테스트.

## 규칙 / Rules

- **R-01** · 모든 코드 · 계약 값(경로, 상태 코드, 오류 코드, 필드, 수치)은 plasurf-docs를 따르고, PR 작업 내용에 근거 문서를 단다. 문서에 없는 값을 코드에서 정하지 않는다. · 확인: PR 본문 "작업 내용"의 근거, `CLAUDE.md` "기준 문서"
- **R-02** · 패키지 구조 · controller는 repository를 직접 쓰지 않는다. `common`은 기능 도메인에 의존하지 않는다. `mediaprocessor`는 controller와 `config`에 의존하지 않는다. 최상위 패키지끼리 순환 의존이 없다. · 확인: `ArchitectureTest`, `docs/code-guide.md` "7. 패키지 의존"
- **R-03** · `*/entity/` · 엔티티에 `@Setter`, `@Data`를 쓰지 않고, 상태 변경은 의도가 드러나는 메서드로 한다. · 확인: `docs/code-guide.md` "2. 상태 변경"
- **R-04** · `*/entity/` · worker(plasurf-infra)가 이 테이블들을 정리한다. 상태 값이나 규칙을 바꾸면 PR 본문 "위험"에 표시하고 worker 영향을 적는다. · 확인: `.github/CODEOWNERS`, plasurf-docs `design/data-lifecycle.md` "계정 파기", `infrastructure/operations.md` "주기 작업 (worker)"
- **R-05** · 스키마 · 이 레포에 마이그레이션 파일을 두지 않는다. 스키마 변경은 plasurf-infra `migrations/`에서 먼저 한다. 계정 파기, 만료 정리, 파일 삭제, 감사 이벤트 전송은 worker 일이라 이 레포에서 구현하지 않는다. · 확인: `CLAUDE.md` "이 레포", `CONTRIBUTING.md` "PR"
- **R-06** · 오류 처리 · 기능 오류는 `ApiException`을 던지고, `code`와 상태는 plasurf-docs의 해당 API 문서 값을 쓴다. 문서에 없는 코드가 필요하면 `결정 필요` 이슈를 먼저 연다. 오류 본문은 `{ code, message, requestId }` 형식이다. · 확인: `docs/code-guide.md` "8. 오류 응답", `ErrorResponseTest`
- **R-07** · 로그 · 비밀번호, 이메일 인증 코드, 재설정 토큰, Access JWT, 갱신 토큰, 쿠키 값, OAuth 콜백의 쿼리 원문(`code`, `state`), 이메일 주소, 신고 증빙 원문을 로그에 남기지 않는다. 요청 객체, DTO, 엔티티를 통째로 찍지 않는다. · 확인: `docs/code-guide.md` "9. 로그"
- **R-08** · 비밀값 · 비밀값을 `src/main/resources`의 yml이나 코드에 넣지 않는다. 로컬 비밀값은 `config/application-local.yml`과 `.env`(docker compose와 `DB_*` 환경 변수용)에만 둔다. · 확인: `README.md` "비밀값", CI 비밀값 검사
- **R-09** · 의존성과 시각 · 생성자 주입을 쓴다. 현재 시각은 `LocalDateTime.now()`를 직접 부르지 않고 `Clock`을 받는다. · 확인: `docs/code-guide.md` "6. 의존성"
- **R-10** · 테스트 · `@DisplayName`은 한국어로 무엇을 확인하는지 쓰고 메서드 이름은 영어로 쓴다. API 문서의 상태 코드, 오류 코드, 처리 조건을 기대값으로 삼고 테스트 위에 근거 문서를 적는다. 버그 수정은 그 버그로 실패하는 테스트를 먼저 쓴다. · 확인: `docs/test-guide.md` "1. 형식", "2. 무엇을 테스트하나", "5. 통과 기준"
- **R-11** · 커밋 · 커밋 메시지는 `타입: 작업 내용` 형식이고, `Co-Authored-By`에 Claude 이름이나 Anthropic 주소를 넣지 않는다. · 확인: `CONTRIBUTING.md` "커밋 메시지", CI Co-Authored-By 검사
- **R-12** · 빌드 재료 · Docker 기본 이미지는 버전과 digest로, Gradle 배포본은 체크섬으로, GitHub Actions는 버전으로 고정한다. · 확인: `Dockerfile`, `gradle/wrapper/gradle-wrapper.properties`, `.github/workflows/ci.yml`

### 알려진 예외 / Known exceptions

이미 정한 임시 결정이다. 아래 범위 안의 변경은 🔴로 지적하지 않는다. 범위를 넘거나 "지울 때"가 된 경우만 지적한다.

- **E-01** · `docker/postgres/flyway-callbacks/afterMigrate__member_grants.sql` · 로컬과 테스트의 회원 계정 권한은 회원 백엔드 권한을 흉내 낸 임시 정의다. `login_throttles`는 행 제한(MEMBER 행만) 없이 테이블 전체 쓰기, 문서에 세부가 없는 읽기 권한은 관리자 테이블만 막는다. 운영 권한이 아니다. 관리자 테이블 차단과 쓰기 거부는 `DatabaseConnectionTest`가 확인한다. · 지울 때: plasurf-infra에 회원 역할 정의가 생기면 · 근거: PR #7, plasurf-docs `infrastructure/postgresql.md` "접근과 권한"
- **E-02** · `.github/workflows/ci.yml` · 포크에서 온 PR은 plasurf-infra 배포 키를 받지 못해 "빌드와 테스트"가 실패한다. 쓰기 권한이 있는 사람만 기여하는 동안 알려진 한계로 둔다. · 지울 때: 외부 기여를 받을 때 (DB 검증을 별도 경로로 나눈다) · 근거: PR #7
- **E-03** · `.github/workflows/pr-review-lite.yml` · `pull_request` 이벤트에서는 이 워크플로 파일이 기준 브랜치가 아니라 PR 쪽 버전으로 돈다. 예외는 이 실행 방식에만 해당한다. 토큰 권한(`permissions`)을 넓히거나, 시크릿을 쓰는 곳을 늘리거나, 리뷰 스크립트를 기준 커밋이 아닌 곳에서 가져오는 변경은 계속 지적한다. · 지울 때: 쓰기 권한자가 늘거나 외부 기여를 받을 때 · 근거: PR #8
- **E-04** · 게시글, 대표 리뷰, 프로필의 영구 삭제 · 지운 대상의 진행 중인 노출 제한(`moderation_actions`)을 같은 트랜잭션에서 종료하지 않는다. 회원 DB 계정은 이 테이블을 읽기만 할 수 있고, 종료하는 DB 함수가 plasurf-infra에 아직 없다. 예외는 이 종료가 빠진 것에만 해당한다. 삭제가 다른 데이터를 남기거나 지운 대상이 회원에게 보이면 지적한다. · 지울 때: plasurf-infra 이슈 3의 함수가 생겨 이슈 #73을 끝낼 때 · 근거: 이슈 #73, PR #72 리뷰, plasurf-docs `design/data-model.md` `moderation_actions`

## 검사 / Checks

- `./gradlew build`: 컴파일, 테스트, `ArchitectureTest`(R-02). CI "빌드와 테스트"
- CI "비밀값 검사": gitleaks로 커밋 기록 전체 검사 (R-08)
- CI "Co-Authored-By 검사": `.github/scripts/check-co-author.sh` (R-11)
- 위 세 검사는 main, dev 룰셋의 필수 검사다. 통과해야 머지된다.

## 위험 경로 / Risky paths

아래 경로의 동작 변경은 위험 점수 72점(HIGH)에서 시작한다. 정의는 `.github/pr-review-lite/review.py`의 `score()`에 있다.

- `auth`, `security`, `config`: 인증과 보안 설정
- `entity`: worker가 정리하는 테이블 (R-04)
- `plasurf-docs`: 계약 기준 커밋
- `workflows`, `codeowners`, `pr-review-lite`, `REVIEW.md`: CI와 리뷰 설정
- `gradle`, `dockerfile`: 빌드 재료 (R-12)
- 원본 키트에 있던 `payments`, `permissions`, `migrations`, `deploy`, `secrets` 등

## 있었던 일 / History

| PR | 상태 / State | 위험 / Risk | 바뀐 곳 / Files | 의도 / Intent | 물을 것 / Question |
| --- | --- | --- | --- | --- | --- |
| #2 chore: worker와 스키마를 plasurf-infra로 분리하고 리뷰어 지정 추가 | merged | — | worker 제거, 서브모듈, CODEOWNERS | 레포 경계(worker와 스키마는 plasurf-infra) 반영 | 엔티티 변경 시 CODEOWNERS 리뷰 요청이 실제로 가는가 |

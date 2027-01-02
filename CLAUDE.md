# plasurf-api 작업 지침

## 이 레포
Plasurf 회원 API(api.plasurf.com)와 media-processor(담당 미정)를 만든다. 주기 작업(worker)은 plasurf-infra 레포가 맡는다(plasurf-docs `design/system-architecture.md` "요청과 권한").
Java 25, Spring Boot 4.2.0, Gradle, PostgreSQL.

- 관리자 API는 다른 레포다.
- DB 쓰기 범위는 plasurf-docs `infrastructure/postgresql.md`의 "접근과 권한"을 따른다.
  - 회원 백엔드: 회원 계정, 프로필, 인증, 장소 기록, 게시글, 미디어, 소셜 관계, 알림, 신고, 스냅샷, 담당 파일 삭제 작업 등록, 감사 이벤트 기록
  - worker(plasurf-infra 레포): 계정 파기, 만료 정리, 파일 삭제와 작업 상태 갱신, 감사 이벤트 전송 상태 갱신. 이 레포에서 구현하지 않는다.
  - 관리자 테이블, 노출 제한과 해제, 장소, 카테고리, 레이블은 관리자 백엔드가 쓴다.
  - 예외: 회원 백엔드와 파기 작업자는 영구 삭제하는 대상의 기존 제한을 DB 함수로만 종료할 수 있다.
- DB 스키마와 마이그레이션(migrate Job 포함)은 plasurf-infra 레포의 `migrations/`가 관리한다(`projects/plasurf-infra.md` "책임"). 이 레포에는 마이그레이션 파일을 두지 않는다.

## 기준 문서
코드는 항상 plasurf-docs를 기준으로 쓴다. 이 레포에 사본을 두지 않는다.
plasurf-docs는 이 레포의 git 서브모듈(`plasurf-docs/`)로 들어 있다. 비어 있으면 `git submodule update --init`으로 받는다.
전체 목차는 plasurf-docs의 `README.md`에 있다. 아래 경로는 모두 plasurf-docs 기준이다.

| 문서 | 읽을 때 |
| --- | --- |
| `design/system-architecture.md` | 처음 작업할 때, 구성 요소나 권한 경계를 건드릴 때 |
| `design/api/README.md`, `design/api/openapi/common.yaml` | 모든 API 작업 (공통 형식, 오류, 페이지, 재시도) |
| `design/api/<기능>.md` | 해당 기능 작업 |
| `design/api/openapi/member.yaml` | 해당 기능 작업. 여기서 경로를 찾아 `member/` 아래 YAML을 따라간다 |
| `design/data-model.md` | 테이블, 제약, 엔티티 작업 |
| `design/authentication.md` | 가입, 로그인, 토큰, 재설정, 탈퇴와 복구 |
| `design/external-integrations.md` | 소셜 로그인(OAuth) 공급자 연동 |
| `design/data-lifecycle.md` | 이미지, 신고 증빙, 프로필 삭제, 탈퇴와 파기, 감사 이벤트 |
| `infrastructure/*.md` | DB 계정과 권한, 버킷, 메일 발송, 로그. worker가 쓰는 테이블을 바꿀 때 (`infrastructure/operations.md` "주기 작업 (worker)") |
| `design/api/admin.md` | 관리자 백엔드와 같이 쓰는 테이블을 건드릴 때 (장소, 노출 제한, 로그인 실패 집계, 감사 이벤트) |
| `policies/product-policy.md` | 규칙과 수치 확인 |
| `product/features/place-discovery-and-records.md` | 장소 탐색, 저장, 대표 리뷰 작업 (신규 구현 범위와 완료 기준) |
| `product/scenarios/README.md` | 기능의 이용 흐름과 웹 구현 현황 확인 |
| `design/decisions.md` | 구현 전에 항상 확인 |

- 작업을 시작할 때 서브모듈이 plasurf-docs 원격 기본 브랜치보다 뒤처졌는지 확인한다. 뒤처졌으면 알린다. 서브모듈 포인터는 사용자가 요청할 때만 올린다.
- 문서끼리 다르거나 문서대로 구현할 수 없으면, 코드를 임의로 맞추지 말고 멈춰서 알린다.
- 문서에 값이 없거나 "구현에서 정한다", 미결정으로 남은 항목은 임의로 정하지 않고 묻는다.
- plasurf-web 코드는 작업에 필요하면 읽기만 한다. 수정, 커밋, PR은 하지 않는다.
- plasurf-web의 가짜 서버와 문서가 다르면 문서가 기준이다.

## 작업 순서
0. **질문부터**: 새 기능이나 막연한 요청은 바로 코드를 쓰지 않고, 이해가 같아질 때까지 묻는다. 작업 지시서를 받은 작업자는 지시서가 이 질문을 마친 결과이니, 지시서의 "멈추고 물을 때"에 해당할 때만 총괄에게 묻는다.
   - 코드와 plasurf-docs에서 찾을 수 있는 사실은 묻지 않고 직접 찾는다. 결정이 필요한 것만 하나씩 묻고, 질문마다 내 추측 답을 붙인다.
   - 같은 것을 다르게 부르는 말이나 문서에 없는 새 용어를 만나면 보고 끝에 "용어 후보"로 적는다(용어, 뜻, 피할 말).
1. **읽기**: 위 표에서 이번 작업에 해당하는 문서를 모두 읽는다.
2. **구현**: 코드를 쓰기 전에 `docs/code-guide.md`를,
   테스트를 쓰기 전에 `docs/test-guide.md`를 읽고 따른다.
3. **확인**
   - `./gradlew build`가 통과해야 한다.
   - API를 바꿨으면 응답을 OpenAPI 스키마와 대조한다.
   - 무엇을 확인했고 무엇을 확인하지 못했는지 나눠서 보고한다.
   - 기준으로 삼은 plasurf-docs 커밋(서브모듈 포인터)을 보고에 적는다.
4. **마무리**: 커밋, 푸시, 이슈, PR은 사용자가 요청할 때만 한다.
   - 요청이 없으면 `CONTRIBUTING.md` 형식에 맞춘 커밋 단위 제안과 메시지 초안만 보고에 붙인다.
   - 요청을 받으면 `CONTRIBUTING.md`에 따라 브랜치, 커밋, 이슈, PR을 만든다.
     PR 본문은 `pr-write` 스킬로 쓰고, 기준 plasurf-docs 커밋을 적는다.
5. **리뷰**: PR이나 브랜치 리뷰를 요청받으면 `pr-review` 스킬로 `REVIEW.md` 규칙에 따라 본다.

## 항상 지킬 것
- `main`과 `dev`에 직접 커밋하거나 푸시하지 않는다. 브랜치 규칙은 `CONTRIBUTING.md`를 따른다.
- 스키마 변경이 필요하면 이 레포에서 만들지 않고 멈춰서 알린다. 변경은 plasurf-infra 레포에서 한다.
- 한도 숫자(5분, 2,000자 등)는 상수로 두고, 주석에 근거 문서의 경로와 절 이름을 적는다. 줄 번호는 적지 않는다.
- 글자 수는 문서 규칙대로 센다: 앞뒤 공백 제거 → NFC → 코드 포인트 수.
  비밀번호는 예외다: 앞뒤 공백을 유지하고 NFC 후 코드 포인트 수를 센다.
- 관리자 백엔드와 같이 지키는 기준(비밀번호 처리 방식, 글자 수 계산, 감사 이벤트 형식, 서명 URL, 이메일 발송 기준)을 바꿔야 하면 멈추고 알린다.
- 로그에는 인증 비밀, 토큰, OAuth 콜백의 쿼리 원문, 이메일, 신고 증빙 원문을 남기지 않는다.
- 비밀값(토큰 서명 키, OAuth 클라이언트 비밀, DB 비밀번호, 로그인 실패 집계 HMAC 키)은 코드와 저장소에 넣지 않는다. 운영 값은 Secret Manager에 있다.

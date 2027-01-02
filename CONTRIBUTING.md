# plasurf-api 기여 가이드

이 레포는 Plasurf 회원 API와 media-processor를 담당한다. 주기 작업(worker)은 plasurf-infra 레포가 맡는다.
API 계약과 정책의 원본은 plasurf-docs(서브모듈)다. AI 작업 지침은 `CLAUDE.md`에 있다.

## 처음 받을 때

```bash
git clone --recurse-submodules https://github.com/Plasurf/plasurf-api.git
```

이미 받았다면 `git submodule update --init`을 실행한다.
plasurf-docs는 private 레포라 접근 권한이 필요하다.

## 브랜치 전략

`main` ← `dev` ← 작업 브랜치

| 브랜치 | 용도 |
| --- | --- |
| `main` | 직접 push하지 않고 PR로만 합친다. `dev`를 머지 커밋으로 합친다. 긴급 수정은 예외다 |
| `dev` | 통합 브랜치. 직접 push하지 않고 작업 브랜치에서 PR로만 합친다 |
| 작업 브랜치 | 항상 최신 `dev`에서 만든다. 긴급 수정 브랜치는 `main`이나 운영 태그에서 만들 수 있다 |

운영 배포는 `main`의 병합 커밋에 `vX.Y.Z` 태그를 붙이고 승인받아 한다. 긴급 수정은 `main`에 반영하고 `dev`에도 바로 반영한다([docs/deployment.md](docs/deployment.md) "긴급 수정").

- 브랜치 이름은 `{타입}/{작업내용}`. 영문 소문자를 쓰고 단어는 하이픈(`-`)으로 잇는다.
  - 예: `feat/signup-session`, `fix/refresh-rotation`, `test/profile-limit`, `ref/error-response`, `chore/gradle-setup`, `docs/code-guide`

### 최초 1회
첫 커밋은 `main`에 만들고, 그 커밋에서 `dev`를 만든다. 그다음부터는 위 규칙을 따른다.

## 커밋 메시지

형식: `타입: 작업 내용` (한국어)

| 타입 | 쓰는 경우 |
| --- | --- |
| `feat` | 기능 추가, 변경 |
| `fix` | 버그나 문서와 다른 동작 수정 |
| `test` | 테스트만 추가, 수정 |
| `ref` | 동작을 바꾸지 않는 구조 개선 |
| `docs` | 문서만 수정 |
| `chore` | 빌드 설정, 의존성, 서브모듈 포인터 등 그 밖의 변경 |

```
feat: 가입 세션 발급 API 추가
fix: 갱신 토큰 회전 시 이전 토큰이 남는 문제 수정
test: 활성 프로필 5개 상한 테스트 추가
ref: 오류 응답 생성을 공통 처리기로 이동
docs: 테스트 작성 기준 추가
chore: plasurf-docs 기준 커밋을 abc1234로 갱신
```

- 하나의 커밋에는 하나의 목적만 담는다. 섞였으면 나누고, 나눌 수 없으면 비중이 큰 타입을 쓴다.
- plasurf-docs 서브모듈 포인터를 올리는 커밋은 다른 변경과 섞지 않는다.
- `Co-Authored-By` 줄에 Claude 이름이나 Anthropic 주소(`noreply@anthropic.com`)를 넣지 않는다. AI 도구가 자동으로 붙이는 줄도 지우고 커밋한다. CI가 검사해서 있으면 실패한다.

## 이슈

이슈는 `.github/ISSUE_TEMPLATE`의 템플릿(작업, 문서 불일치, 결정 필요)으로 만든다.
아래 라벨은 GitHub 레포에 먼저 만들어 둔다. 문서 불일치와 결정 필요 템플릿은 라벨을 자동으로 붙인다.

| 라벨 | 붙일 때 |
| --- | --- |
| `feat`, `fix`, `test`, `ref`, `docs`, `chore` | 커밋 타입과 같은 기준 |
| `문서 불일치` | plasurf-docs 문서끼리 다르거나 문서대로 구현할 수 없을 때 |
| `결정 필요` | 문서에 값이 없거나 "구현에서 정한다", 미결정으로 남은 항목 |

## PR

- 작업 브랜치에서 `dev`로 올린다. 릴리스와 긴급 수정만 `main`으로 올린다. 제목은 커밋 메시지 형식을 따른다.
- 본문은 `.github/pull_request_template.md`를 따른다. "의도"에 푸는 문제와 왜 지금인지 쓰고, 작업 내용의 항목마다 근거 문서(plasurf-docs 경로#절)를 단다. "테스트 계획"에는 실제로 실행한 명령과 결과를 적는다. 기준 plasurf-docs 커밋은 확인 절에 적는다.
- 합치기 전에 CI 3개(빌드와 테스트, 비밀값 검사, Co-Authored-By 검사)가 통과해야 한다. main과 dev 룰셋이 이를 강제한다.
- 스키마 변경이 필요하면 이 레포가 아니라 plasurf-infra 레포(`migrations/`)에서 먼저 한다.
- 셀프 머지는 피한다. 리뷰어가 없으면 PR 본문에 변경 내용을 분명히 남긴다.

### PR 리뷰

리뷰 규칙은 [REVIEW.md](REVIEW.md)에 있다. 리뷰는 의도 → 필요성 → 설계 → 코드 → 테스트 순서로 본다.

- 자동 리뷰는 [코드래빗](https://docs.coderabbit.ai)이 한다. 설정은 [.coderabbit.yaml](.coderabbit.yaml)에 있다. 리뷰 요약과 줄 단위 지적을 PR 댓글로 남기고, 지적은 Critical, Major, Minor, Trivial, Info로 나뉜다. 위험 라벨은 붙지 않는다.
- 기본 브랜치(dev)로 가는 PR은 열릴 때 자동으로 리뷰한다. 초안 PR은 빠진다. 별이 10개 미만인 공개 레포는 수동 실행이 필요할 수 있으니, 리뷰가 시작되지 않으면 `@coderabbitai review` 댓글을 단다. `main`으로 가는 긴급 수정 PR은 자동으로 리뷰하지 않으므로 같은 댓글로 요청한다.
- 위험 점수는 리뷰를 얼마나 꼼꼼히 할지 정한다. `pr-write`와 `pr-review` 스킬이 로컬에서 계산한다. HIGH(인증, 보안 설정, 엔티티, 빌드 재료, plasurf-docs 기준 커밋, CI와 리뷰 설정)면 사람이 리뷰한다. 위험 점수만으로는 머지를 막지 않는다.
- 머지 기준: 필수 검사(빌드와 테스트, 비밀값 검사, Co-Authored-By 검사)가 통과하고, Critical, Major 지적이 모두 아래 셋 중 하나로 처리됐다.
  - 고친다.
  - 근거를 답글로 남긴다. 이미 정한 임시 결정이면 [REVIEW.md](REVIEW.md) "알려진 예외"에 올려 다음 리뷰부터 지적되지 않게 한다.
  - 이슈로 넘기고 답글에 이슈 번호를 남긴다.
  - 근거 답글과 이슈 이관은 작성자가 아닌 사람이 근거와 남는 위험을 확인하고 승인해야 처리된 것으로 본다.
- Minor, Trivial, Info 지적은 머지를 막지 않는다. 고칠지 이슈로 넘길지 작성자가 정한다.
- 코드래빗은 머지를 막지 않고, 자동 승인은 켜지 않는다. 위 머지 기준은 사람이 확인한다.
- push하면 마지막 리뷰 뒤에 추가된 커밋을 리뷰한다. 리뷰한 push가 5번이 되면 자동 리뷰가 멈춘다. 머지 기준을 채웠으면 리뷰를 다시 받으려고 커밋을 더하지 않는다.
- 2회차부터 새로 나온 Critical, Major는 누가, 어떤 입력으로, 무엇이 깨지는지 쓸 수 있을 때만 고친다. 쓸 수 없으면 그 이유를 답글로 남긴다(위 둘째 방법).
- 코드래빗에 커밋을 맡기는 명령(`fix comments`, `autofix`, `local commit`)은 쓰지 않는다. 커밋은 작성자가 확인하고 올린다.
- 자주 쓰는 명령. PR 댓글에 명령만 한 줄로 적는다.

  | 댓글 | 하는 일 |
  | --- | --- |
  | `@coderabbitai review` | 마지막 리뷰 뒤에 추가된 커밋을 리뷰한다 |
  | `@coderabbitai full review` | PR의 모든 파일을 처음부터 다시 리뷰한다 |
  | `@coderabbitai pause` | 이 PR의 자동 리뷰를 멈춘다 |
  | `@coderabbitai resume` | 자동 리뷰를 다시 켜고, 멈춘 동안 push한 커밋을 리뷰한다 |

- 엔티티(`*/entity/`)를 바꾸면 CODEOWNERS로 리뷰 요청이 간다. worker가 그 테이블을 정리하기 때문이다.
- Claude Code에서는 `pr-write` 스킬로 본문을 쓰고, `pr-review` 스킬로 같은 규칙의 로컬 리뷰를 돌린다(`.claude/skills/`).

## 커밋하지 않는 것

`.env`, 키 파일, 비밀값 (토큰 서명 키, OAuth 클라이언트 비밀, DB 비밀번호, HMAC 키)

## 함께 보는 문서

- 코드 작성 기준: `docs/code-guide.md`
- 테스트 작성 기준: `docs/test-guide.md`

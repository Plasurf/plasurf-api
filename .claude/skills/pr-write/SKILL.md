---
name: pr-write
description: plasurf-api의 작업 브랜치로 PR 본문을 쓸 때 쓴다. "PR 써줘", "PR 올려줘", "PR 본문 정리해줘" 같은 요청이면 사용한다. diff, 커밋, 이슈, plasurf-docs 근거로 .github/pull_request_template.md를 채우고, 머지 위험(문과 피해 반경)을 판단해 적는다. 이미 열린 PR을 리뷰하는 일에는 pr-review를 쓴다.
---

# PR 쓰기

PR 본문은 리뷰의 입력이다. 리뷰어에게 세 가지를 준다: 무엇이 바뀌었나(의도와 작업 내용), 작동한다는 증거(테스트 계획), 어디에 눈을 써야 하나(머지 위험). 서론 없이 짧게 쓰고, 말은 plasurf-docs의 용어를 그대로 쓴다.

## 순서

1. **범위 확인.** 기준은 `origin/dev`다. `git fetch origin` 뒤 `git log --oneline origin/dev..HEAD`, `git diff --stat origin/dev...HEAD`, `git diff origin/dev...HEAD`를 읽는다. 관련 이슈가 있으면 `gh issue view`로 읽는다.
2. **의도.** 이 PR이 푸는 문제와 왜 지금 바꾸는지 한두 문장으로 쓴다. 커밋, 이슈, 대화에서 근거를 찾지 못하면 지어내지 말고 멈춰서 사용자에게 묻는다. 의도가 둘 이상으로 갈라지면 PR을 나누자고 제안한다.
3. **작업 내용.** 변경마다 근거 문서를 단다: `plasurf-docs 경로#절`. 그 절이 이 브랜치에 커밋된 서브모듈 포인터의 문서에 실제로 있는지 확인한다: `git -C plasurf-docs show $(git rev-parse HEAD:plasurf-docs):<경로>`. 로컬 체크아웃(`plasurf-docs/` 폴더)은 포인터와 다를 수 있어 근거로 쓰지 않는다. 그 커밋이 로컬에 없으면 체크아웃은 그대로 두고 커밋만 받는다: `git -C plasurf-docs fetch origin $(git rev-parse HEAD:plasurf-docs)`. 그래도 읽을 수 없으면 근거를 "미검증"으로 표시한다. 근거가 없는 변경은 "근거 없음"으로 표시하고 사용자에게 묻는다. "이번에 하지 않은 것"도 적는다.
   - 흐름이나 구조가 바뀌었으면 목록 앞에 가장 작은 그림 하나를 둔다. 로직은 의사코드, 요청 흐름은 호출 트리, 패키지 이동은 패키지 트리. 리뷰어에게 필요한 호출과 경계만 남긴다. 한 줄짜리 변경에는 넣지 않는다. 모양 예시(이름은 실제 코드의 이름을 쓴다):

     ```text
     POST /auth/login
       LoginService.login
         LoginThrottle.check      ← 이번에 추가
         PasswordVerifier.verify
         SessionIssuer.issue
     ```

4. **테스트 계획.** `./gradlew build`를 실제로 실행하고 결과(통과 여부, 테스트 수)를 적는다. 추가하거나 바꾼 테스트 클래스와 `@DisplayName`을 적는다.
   - 증거는 전후로 보여 준다. 버그 수정이면 고치기 전에 실패한 테스트 이름과 실패 메시지, 고친 뒤 통과한 결과를 적는다. 새 기능이면 API 호출 한 번의 요청과 응답 요약을 적는다.
   - 실행하지 않은 것을 실행했다고 쓰지 않는다.
5. **위험.** 두 가지를 쓴다.
   - **머지 위험.** 문과 피해 반경을 판단해 적는다. 문은 "양쪽"이나 "한쪽" 하나만 적는다. 애매하면 한쪽 문으로 적는다.
     - 한쪽 문(머지 뒤 되돌려도 남는 것): 데이터를 지우거나 덮어씀, 메일 발송, 계약 값(경로, 필드, 오류 코드) 변경이나 제거, 토큰과 세션 형식 변경(기존 로그인이 깨짐), 비밀번호 처리 방식 변경
     - 양쪽 문(되돌리면 끝): 조회 API 추가, 내부 리팩터링, 테스트 추가, 문서 수정
     - 피해 반경은 "잘못되면 무엇이 깨지나"를 한 줄로 쓴다. 예: 회원 로그인 전체, 장소 검색 응답 하나
   - **위험 경로.** 바뀐 경로로 템플릿의 체크박스를 표시한다. 위험 점수는 직접 매기지 않고 스크립트로 계산한다:
     `git show origin/dev:.github/pr-review-lite/review.py > build/pr-review/review.py && python3 -I build/pr-review/review.py local . --base origin/dev --head HEAD` (스크립트는 이 브랜치가 아닌 `origin/dev`의 것을 쓴다. `mkdir -p build/pr-review` 먼저)
     출력의 `score`와 `grade`를 확인만 하고 본문에는 체크박스만 남긴다. 점수가 HIGH인데 양쪽 문으로 적었다면 이유를 한 줄 붙인다.
6. **확인.** 기준 plasurf-docs 커밋은 이 브랜치에 커밋된 서브모듈 포인터로 적는다: `git rev-parse --short HEAD:plasurf-docs`. `git -C plasurf-docs rev-parse HEAD`는 로컬 체크아웃을 읽어 포인터와 다를 수 있다(PR #89에서 `55e6e97` 대 `be3e3fe`). 둘이 다르면 그 사실을 "확인하지 못한 것"에 적는다. 확인한 것과 확인하지 못한 것을 나눠 적는다. 확인하지 못한 것은 리뷰어가 볼 목록이다.
7. **보여 주고 기다린다.** 제목(`타입: 작업 내용`, 한국어)과 본문 초안을 보여 준다. push와 `gh pr create --base dev`는 사용자가 승인한 뒤에만 한다.

## 완료 기준

- 의도가 한두 문장이고 diff와 맞는다.
- 작업 내용의 모든 항목에 근거 문서가 있거나 "근거 없음"이 표시돼 있다.
- 테스트 계획에 실제로 실행한 명령과 결과가 있고, 버그 수정이면 전후 증거가 있다.
- 문과 피해 반경이 적혀 있다.

## 하지 말 것

- PR 본문과 커밋에 Claude 표시(`Co-Authored-By: Claude`, "Generated with Claude Code")를 넣지 않는다. CI가 커밋을 검사한다.
- 스크린샷과 녹화 칸은 만들지 않는다. 백엔드라 테스트 결과와 API 응답으로 대신한다.
- 사용자 승인 없이 push하거나 PR을 만들거나 고치지 않는다.

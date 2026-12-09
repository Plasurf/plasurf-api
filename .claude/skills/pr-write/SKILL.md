---
name: pr-write
description: plasurf-api의 작업 브랜치로 PR 본문을 쓸 때 쓴다. "PR 써줘", "PR 올려줘", "PR 본문 정리해줘" 같은 요청이면 사용한다. diff, 커밋, 이슈, plasurf-docs 근거로 .github/pull_request_template.md를 채운다. 이미 열린 PR을 리뷰하는 일에는 pr-review를 쓴다.
---

# PR 쓰기

PR 본문은 리뷰의 입력이다. Codex 리뷰와 사람 리뷰 모두 "의도"와 diff가 맞는지부터 본다. 그래서 의도와 테스트 계획을 가장 공들여 쓴다.

## 순서

1. **범위 확인.** 기준은 `origin/dev`다. `git fetch origin` 뒤 `git log --oneline origin/dev..HEAD`, `git diff --stat origin/dev...HEAD`, `git diff origin/dev...HEAD`를 읽는다. 관련 이슈가 있으면 `gh issue view`로 읽는다.
2. **의도.** 이 PR이 푸는 문제와 왜 지금 바꾸는지 한두 문장으로 쓴다. 커밋, 이슈, 대화에서 근거를 찾지 못하면 지어내지 말고 멈춰서 사용자에게 묻는다. 의도가 둘 이상으로 갈라지면 PR을 나누자고 제안한다.
3. **작업 내용.** 변경마다 근거 문서를 단다: `plasurf-docs 경로#절`. 서브모듈(`plasurf-docs/`)에서 그 절이 실제로 있는지 확인한다. 근거가 없는 변경은 "근거 없음"으로 표시하고 사용자에게 묻는다. "이번에 하지 않은 것"도 적는다.
4. **테스트 계획.** `./gradlew build`를 실제로 실행하고 결과(통과 여부, 테스트 수)를 적는다. 추가하거나 바꾼 테스트 클래스와 `@DisplayName`을 적는다. 실행하지 않은 것을 실행했다고 쓰지 않는다.
5. **위험.** 바뀐 경로로 템플릿의 체크박스를 표시한다. 위험 점수는 직접 매기지 않고 스크립트로 계산한다:
   `python3 -I .github/pr-review-lite/review.py local . --base origin/dev --head HEAD`
   출력의 `score`와 `grade`를 확인만 하고 본문에는 체크박스만 남긴다.
6. **확인.** 기준 plasurf-docs 커밋은 `git -C plasurf-docs rev-parse --short HEAD`로 적는다. 확인한 것과 확인하지 못한 것을 나눠 적는다. 확인하지 못한 것은 리뷰어가 볼 목록이다.
7. **보여 주고 기다린다.** 제목(`타입: 작업 내용`, 한국어)과 본문 초안을 보여 준다. push와 `gh pr create --base dev`는 사용자가 승인한 뒤에만 한다.

## 완료 기준

- 의도가 한두 문장이고 diff와 맞는다.
- 작업 내용의 모든 항목에 근거 문서가 있거나 "근거 없음"이 표시돼 있다.
- 테스트 계획에 실제로 실행한 명령과 결과가 있다.

## 하지 말 것

- PR 본문과 커밋에 Claude 표시(`Co-Authored-By: Claude`, "Generated with Claude Code")를 넣지 않는다. CI가 커밋을 검사한다.
- 스크린샷과 녹화 칸은 만들지 않는다. 백엔드라 테스트 계획으로 대신한다.
- 사용자 승인 없이 push하거나 PR을 만들거나 고치지 않는다.

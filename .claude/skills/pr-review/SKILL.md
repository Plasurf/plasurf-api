---
name: pr-review
description: plasurf-api의 PR이나 로컬 브랜치를 REVIEW.md 규칙으로 리뷰할 때 쓴다. "PR 리뷰해줘", "#3 봐줘", "머지해도 돼?", "이 브랜치 리뷰" 같은 요청이면 사용한다. 의도, 필요성, 설계, 코드, 테스트 순서로 보고 위험 점수와 🟢🟠🔴 표를 낸다. PR 본문을 쓰는 일에는 pr-write를 쓴다.
---

# PR 리뷰

사람의 시간은 의도와 설계에 쓴다. 줄 단위 지적은 짧게, 규칙 ID와 함께 남긴다.

## 순서

1. **대상 준비.** PR 번호면 `gh pr view N --json title,body,headRefName,baseRefName,files`와 `git fetch origin pull/N/head:pr-N`으로 받는다. 로컬 브랜치면 `origin/dev...HEAD`를 본다. `REVIEW.md`를 처음부터 끝까지 읽는다.
2. **의도.** PR 본문의 "의도"와 diff가 맞는지 본다.
   - 분명하고 diff와 맞으면 🟢
   - 비었거나 불분명하면 🟠. 작성자에게 의도를 다시 적어 달라고 요청하는 문장을 리뷰에 넣는다
   - 본문과 diff가 어긋나면 🔴
3. **필요성.** 지적을 "꼭 고칠 것"(버그, 보안, 데이터 손실, 규칙 위반)과 "덜 급한 것"으로 나눈다.
4. **설계.** `REVIEW.md` 규칙(R-02 패키지 의존, R-04 엔티티와 worker, R-05 스키마와 worker 경계 등)과 맞는지 본다. 반창고 코드를 찾는다: 원인을 고치지 않고 예외를 삼키거나, 특정 값만 피해 가는 분기를 덧붙이거나, 실패를 기본값으로 덮는 코드.
5. **코드.** 바뀐 줄에서 놓친 조건과 버그를 찾는다. 지적은 다섯 개 이내, 규칙을 쓴 지적은 본문을 `[R-07]`처럼 시작한다. 형식과 문법은 지적하지 않는다.
6. **테스트.** PR의 테스트 계획 명령을 다시 돌린다. 기본은 `./gradlew build`. 바뀐 규칙에 맞는 테스트가 있는지, 버그 수정이면 먼저 실패하는 테스트가 있는지 본다(R-10).
7. **의도 점검 네 칸.** 짧게 적는다.
   - 확인한 것 (known known)
   - 모른다는 것을 아는 것, 확인할 목록 (known unknown)
   - 관행이라 안 적었을 수 있는 것 (unknown known): 예: worker 영향, 로그 금지 값
   - 놓쳤을 수 있는 것 (unknown unknown): 위험 경로인데 테스트가 없는 곳
8. **표 만들기.** 리뷰를 JSON으로 `build/pr-review/review.json`에 쓴다. 모양은 `intent`, `architecture`(문자열), `assessments.intent|architecture|tests`(`grade`: green, orange, red와 `reason_ko`, `reason_en`), `comments`(`path`, `line`, `severity`: blocking, suggestion, minor, `body`)다. 그다음 스크립트로 위험 점수와 표를 만든다. 점수는 직접 매기지 않는다:
   `python3 -I .github/pr-review-lite/review.py local . --base origin/dev --head HEAD --review-json build/pr-review/review.json --markdown`
   PR 번호를 볼 때는 `--head pr-N`을 쓴다.
9. **보고.** 표 전체, 꼭 고칠 것과 덜 급한 것, 네 칸 점검을 보여 준다. 위험 점수가 HIGH이거나 PR 본문 "위험"에 표시가 있으면 "사람 리뷰 필요"라고 적는다.

## 완료 기준

- 스크립트가 낸 위험 점수와 🟢🟠🔴 표가 있다.
- 모든 지적이 "꼭 고칠 것" 또는 "덜 급한 것"으로 나뉘어 있다.
- 테스트를 실제로 돌렸는지와 결과가 적혀 있다.

## 하지 말 것

- 사용자 승인 없이 GitHub에 리뷰나 코멘트를 게시하거나, 라벨을 붙이거나, 머지하지 않는다.
- 돌리지 않은 테스트를 돌렸다고 쓰지 않는다. 위험 점수나 CI 상태를 추정해서 쓰지 않는다.
- 문서에 없는 규칙으로 막지 않는다. 필요하면 "REVIEW.md에 없는 제안"으로 따로 적는다.

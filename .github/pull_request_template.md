## 의도
<!-- 이 PR이 푸는 문제와 왜 지금 바꾸는지 한두 문장. 리뷰는 이 문장과 diff가 맞는지부터 본다. -->
<!-- 한 문장으로 쓰기 어렵다면 PR을 나누는 것을 먼저 고민한다. -->

## 작업 내용
<!-- 변경마다 근거 문서를 단다. 예: 오류 응답에 fieldErrors 추가 (근거: plasurf-docs design/api/openapi/common.yaml#Error) -->
-

이번에 하지 않은 것:
-

## 테스트 계획
<!-- 리뷰어와 에이전트가 그대로 다시 돌릴 수 있게 명령과 결과를 적는다. -->
- [ ] `./gradlew build` 통과
- 추가하거나 바꾼 테스트:
- 직접 실행한 확인 (명령과 결과):

## 위험
<!-- 해당하는 곳에 표시한다. 하나라도 있으면 사람이 리뷰한다. 규칙은 REVIEW.md -->
- [ ] 인증, 보안 (`auth/`, `config/`, 토큰, 쿠키)
- [ ] 엔티티 (`*/entity/`): worker 영향, CODEOWNERS 리뷰 요청됨
- [ ] 빌드 재료 (`build.gradle`, Gradle wrapper, `Dockerfile`)
- [ ] plasurf-docs 기준 커밋 변경
- [ ] CI, CODEOWNERS, PR 리뷰 설정 (`.github/`)

## 확인
- 기준 plasurf-docs 커밋:
- 확인한 것:
- 확인하지 못한 것:

## 관련 이슈
closes #

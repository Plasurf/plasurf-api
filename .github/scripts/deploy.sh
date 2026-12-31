#!/usr/bin/env bash
# 기록된 digest의 이미지를 Cloud Run에 새 리비전으로 띄우고 트래픽을 옮긴다. deploy-service.yml에서 실행한다.
# 환경 변수: TOKEN(GCP access token), REPOSITORY, SERVICE, REGION, TAG, SHA, DIGEST, RUNNER_TEMP
set -euo pipefail

: "${TOKEN:?}" "${REPOSITORY:?}" "${SERVICE:?}" "${REGION:?}" "${TAG:?}" "${SHA:?}" "${DIGEST:?}"
fail() { echo "::error::$1"; exit 1; }

# 아래 redact의 sed 식에 넣기 전에 형식을 본다. 값은 프로젝트 ID가 들어 있어 출력하지 않는다.
[[ $REPOSITORY =~ ^[a-z0-9.-]+/[a-z][a-z0-9-]*/[a-z0-9._-]+$ ]] || fail "이미지 저장소 주소의 형식이 아닙니다."
project=$(cut -d/ -f2 <<<"$REPOSITORY")

umask 077
work=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/deploy.XXXXXX")
trap 'rm -rf "$work"' EXIT
# 토큰은 프로세스 인자에 남지 않게 gcloud에는 파일로, docker에는 표준 입력으로 준다.
printf '%s' "$TOKEN" >"$work/token"

# 공개 로그다. 오류 문구에 섞이는 프로젝트 ID와 번호, 서비스 주소를 가린다.
redact() {
  sed -E -e "s#https?://[^[:space:]]+#<url>#g" -e "s#[A-Za-z0-9.-]+\.run\.app#<url>#g" \
    -e "s#(projects|namespaces)/[^/[:space:]]+#\1/<project>#g" -e "s#${project}#<project>#g"
}
# 성공하면 표준 출력만 넘기고, 실패할 때만 가린 출력을 보여 준다.
call() {
  if "$@" >"$work/out" 2>"$work/err"; then
    cat "$work/out"
  else
    cat "$work/err" "$work/out" | redact >&2
    return 1
  fi
}
gc() { call gcloud --quiet --project "$project" --access-token-file "$work/token" "$@"; }
describe() { gc run services describe "$SERVICE" --region "$REGION" --format=json; }
# 트래픽 100%를 받는 리비전이 하나일 때만 그 이름을 낸다. 없거나 나뉘어 있으면 빈 값이다.
serving() { jq -r '[.status.traffic[]? | select(.percent == 100) | .revisionName] | if length == 1 then .[0] else "" end' <<<"$1"; }

printf '%s' "$TOKEN" | call docker login -u oauth2accesstoken --password-stdin "https://${REPOSITORY%%/*}" >/dev/null ||
  fail "이미지 저장소에 로그인하지 못했습니다."

# 저장소의 태그가 CI 뒤에 기록한 이미지와 같은 것을 가리켜야 한다.
found=$(call docker buildx imagetools inspect "$REPOSITORY/api:$SHA" --format '{{.Manifest.Digest}}') ||
  fail "이미지 저장소에서 이 커밋의 이미지를 확인하지 못했습니다."
[ "$found" = "$DIGEST" ] || fail "저장소의 이 커밋 이미지($(redact <<<"$found"))가 기록된 digest($DIGEST)와 다릅니다."

before=$(describe) || fail "배포 전 서비스 상태를 조회하지 못했습니다."
previous=$(serving "$before")
# 배포가 중간에 끊겨도 되돌릴 리비전을 알 수 있게 바꾸기 전에 적는다. 다시 실행하면 그때 받는 리비전이 기준이 된다.
echo "배포 전 리비전: ${previous:-하나로 정할 수 없음}" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"

check="배포 전 리비전: ${previous:-하나로 정할 수 없음}. 지금 트래픽을 받는 리비전을 Cloud Run에서 확인하세요."
gc run services update "$SERVICE" --region "$REGION" --image "$REPOSITORY/api@$DIGEST" >/dev/null ||
  fail "새 리비전을 배포하지 못했습니다. 새 리비전이 준비되지 못한 것이면 이전 리비전이 계속 받습니다. $check"

# gcloud가 성공으로 끝나도 새 리비전이 준비되지 않았으면 트래픽을 옮기지 않는다.
after=$(describe) || fail "배포 뒤 서비스 상태를 조회하지 못했습니다. $check"
current=$(jq -r '.status.latestCreatedRevisionName // ""' <<<"$after")
ready=$(jq -r '.status.latestReadyRevisionName // ""' <<<"$after")
[ -n "$current" ] && [ "$current" = "$ready" ] || fail "새 리비전 ${current:-(이름 없음)}이 준비되지 않았습니다. $check"

# 롤백하면 트래픽이 리비전에 고정돼 새 리비전이 받지 않는다. 최신 리비전으로 되돌린다.
gc run services update-traffic "$SERVICE" --region "$REGION" --to-latest >/dev/null ||
  fail "트래픽을 새 리비전 $current 로 옮기지 못했습니다. $check"
final=$(describe) || fail "트래픽을 옮긴 뒤 서비스 상태를 조회하지 못했습니다. $check"
[ "$(serving "$final")" = "$current" ] || fail "새 리비전 $current 이 트래픽 100%를 받지 않습니다. $check"

{
  echo "## 운영 배포 완료 $SERVICE $TAG"
  echo
  echo "| 항목 | 값 |"
  echo "|---|---|"
  echo "| 태그 | \`$TAG\` |"
  echo "| 커밋 | \`$SHA\` |"
  echo "| 이미지 digest | \`$DIGEST\` |"
  echo "| 새 리비전 | \`$current\` |"
  echo "| 롤백 대상 | ${previous:-정할 수 없음} |"
  echo
  if [ -z "$previous" ]; then
    echo "배포 전에 트래픽 100%를 받던 리비전이 없거나 나뉘어 있어 롤백 명령을 적지 않습니다."
  elif [ "$previous" = "$current" ]; then
    echo "배포 전과 같은 리비전이라 롤백 명령을 적지 않습니다."
  else
    echo "롤백: \`gcloud run services update-traffic $SERVICE --region $REGION --to-revisions $previous=100\`"
  fi
} | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"

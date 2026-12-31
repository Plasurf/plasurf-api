#!/usr/bin/env bash
# 운영 배포를 승인받기 전에 태그와 승인 설정을 확인하고, 승인자가 볼 내용을 남긴다. 설명: docs/deployment.md.
# plasurf-infra 서브모듈을 받은 뒤에 실행한다. sha와 digest는 $GITHUB_OUTPUT에 남긴다.
# 환경 변수: GITHUB_REPOSITORY, GH_TOKEN
# 사용: .github/scripts/verify-release.sh <태그>
set -euo pipefail

# 값에 든 %와 줄바꿈이 워크플로 명령으로 다시 해석되지 않게 바꾼다.
fail() {
  local message=${1//'%'/%25}
  message=${message//$'\r'/%0D}
  echo "::error::${message//$'\n'/%0A}"
  exit 1
}
# 커밋 제목처럼 바깥에서 온 글자가 요약 표를 깨거나, 로그에서 워크플로 명령(::, ##[)으로 읽히지 않게 바꾼다.
escape() {
  local text=${1//$'\r'/ }
  text=${text//$'\n'/ }
  printf '%s' "$text" | sed -e 's/&/\&amp;/g' -e 's/|/\&#124;/g' -e 's/`/\&#96;/g' -e 's/</\&lt;/g' \
    -e 's/>/\&gt;/g' -e 's/\[/\&#91;/g' -e 's/\\/\&#92;/g' -e 's/::/\&#58;\&#58;/g'
}

tag=${1:?태그를 주세요}
repo=${GITHUB_REPOSITORY:?}
cd "$(git rev-parse --show-toplevel)"

[[ $tag =~ ^v(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)$ ]] || fail "$tag 태그는 vX.Y.Z 형식이 아닙니다."

sha=$(git rev-parse --verify --quiet "refs/tags/$tag^{commit}") || fail "$tag 태그가 없습니다."
git fetch --quiet origin main || fail "origin의 main을 받지 못했습니다."
git merge-base --is-ancestor "$sha" origin/main || fail "$sha 커밋은 main에 없습니다. main의 병합 커밋에 태그를 붙이세요."

# main의 필수 검사는 image.yml이 ci.yml을 불러 돌리므로 image.yml의 실행을 본다.
# dev의 커밋은 병합 커밋을 통해 main에 포함되지만 main에서 돈 실행이 없어 여기서 막힌다.
passed=$(gh api "repos/$repo/actions/workflows/image.yml/runs?head_sha=$sha&branch=main&event=push&status=success" --jq .total_count) ||
  fail "'이미지' 워크플로 결과를 조회하지 못했습니다."
[ "$passed" -gt 0 ] || fail "$sha 커밋에는 main에서 성공한 '이미지' 워크플로 실행이 없습니다. main의 병합 커밋에 태그를 붙이세요."

# 상태는 최신순이다. 사람이나 다른 앱이 같은 이름으로 적은 상태는 세지 않는다.
digest=$(gh api "repos/$repo/commits/$sha/statuses?per_page=100" \
  --jq '[.[] | select(.context == "이미지 digest" and .state == "success" and .creator.login == "github-actions[bot]")][0].description // ""') ||
  fail "커밋 상태를 조회하지 못했습니다."
[[ $digest =~ ^sha256:[0-9a-f]{64}$ ]] || fail "$sha 커밋에 기록된 이미지 digest가 없습니다. '이미지' 워크플로 실행을 확인하세요."

# 없는 환경을 쓰는 작업이 돌면 GitHub가 보호 없는 환경을 만들어 승인 없이 배포된다. 그래서 배포 작업보다 먼저 본다.
environment=$(gh api "repos/$repo/environments/production") ||
  fail "production 환경을 확인하지 못했습니다. 환경과 승인자를 먼저 설정하세요."
jq -e 'any(.protection_rules[]; .type == "required_reviewers" and (.reviewers | length > 0))' <<<"$environment" >/dev/null ||
  fail "production 환경에 필수 승인자가 없습니다."
jq -e '.deployment_branch_policy.custom_branch_policies == true' <<<"$environment" >/dev/null ||
  fail "production 환경을 쓸 수 있는 ref가 v* 태그로 제한되지 않았습니다."
policies=$(gh api "repos/$repo/environments/production/deployment-branch-policies" \
  --jq '[.branch_policies[] | "\(.type) \(.name)"] | join(",")') ||
  fail "production 환경의 태그 제한을 조회하지 못했습니다."
[ "$policies" = "tag v*" ] || fail "production 환경은 v* 태그만 허용해야 합니다."

# 커밋이 가리키는 plasurf-infra의 마지막 마이그레이션 번호. infra는 비공개라 파일 이름은 출력하지 않는다.
[ -e plasurf-infra/.git ] || fail "plasurf-infra 서브모듈이 없습니다."
schema_version() {
  local pointer files version
  pointer=$(git rev-parse --verify --quiet "$1:plasurf-infra") || return 1
  files=$(git -C plasurf-infra ls-tree --name-only "$pointer" migrations/sql/) || return 1
  version=$(sed -n 's#^migrations/sql/V\([0-9][0-9]*\)__.*#\1#p' <<<"$files" | sort -n | tail -1)
  [ -n "$version" ] && echo "$version"
}
version=$(schema_version "$sha") || fail "$sha 커밋의 DB 스키마 버전을 구하지 못했습니다."

# 직전에 성공한 운영 배포. 새 배포가 성공하면 GitHub가 이전 것을 inactive로 바꾸므로 둘 다 성공으로 본다.
# 거절되거나 실패한 배포가 쌓여도 놓치지 않도록 모든 페이지를 읽는다.
deployments=$(gh api --paginate "repos/$repo/deployments?environment=production&per_page=100" \
  --jq '.[] | "\(.id) \(.sha) \(.ref)"') || fail "이전 배포 목록을 조회하지 못했습니다."
previous_sha=""
previous_ref=""
while read -r id commit ref; do
  [ -n "$id" ] || continue
  state=$(gh api "repos/$repo/deployments/$id/statuses?per_page=1" --jq '.[0].state // ""') ||
    fail "이전 배포의 상태를 조회하지 못했습니다."
  if [ "$state" = success ] || [ "$state" = inactive ]; then
    previous_sha=$commit
    previous_ref=$ref
    break
  fi
done <<<"$deployments"

previous="없음"
previous_version=""
if [ -n "$previous_sha" ]; then
  previous_version=$(schema_version "$previous_sha") || fail "직전 배포 커밋의 DB 스키마 버전을 구하지 못했습니다."
  previous="$(escape "$previous_ref") (${previous_sha:0:12})"
fi

title=$(git log -1 --format=%s "$sha")

{
  echo "sha=$sha"
  echo "digest=$digest"
} >>"${GITHUB_OUTPUT:-/dev/null}"

{
  echo "## 운영 배포 요청 $tag"
  echo
  echo "| 항목 | 값 |"
  echo "|---|---|"
  echo "| 태그 | \`$tag\` |"
  echo "| 커밋 | \`$sha\` $(escape "$title") |"
  echo "| CI | main에서 성공 |"
  echo "| 이미지 digest | \`$digest\` |"
  echo "| DB 버전 | 이 커밋 V$version, 직전 배포 ${previous_version:+V}${previous_version:-없음} |"
  echo "| 직전 배포 | $previous |"
  echo
  if [ "$version" != "$previous_version" ]; then
    echo "**plasurf-infra의 마이그레이션이 V${version}까지 성공했는지 확인한 뒤 승인하세요.**"
  else
    # 마이그레이션만 성공하고 앱 배포가 실패하면 직전 성공 배포의 번호와 실제 DB가 다르다.
    echo "DB 버전이 직전에 성공한 배포와 같습니다. 그 뒤에 실패하거나 중단된 배포가 있으면 운영 DB에 적용된 버전과 이 커밋이 맞는지 확인한 뒤 승인하세요."
  fi
  echo
  echo "이미지 처리기는 이 배포에 들어 있지 않습니다."
} | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"

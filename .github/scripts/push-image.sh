#!/usr/bin/env bash
# 체크아웃한 커밋의 이미지를 전체 커밋 SHA 태그로 빌드해 올린다. image.yml에서 실행한다.
# 같은 태그가 이미 있으면 다시 만들지 않는다. digest는 $GITHUB_OUTPUT에 digest=sha256:...로 남긴다.
# 사용: .github/scripts/push-image.sh <이미지 주소(태그 제외)> <커밋 SHA>
set -euo pipefail

name="${1:?이미지 주소를 주세요}"
sha="${2:?커밋 SHA를 주세요}"
cd "$(git rev-parse --show-toplevel)"

if [ "$(git rev-parse HEAD)" != "$sha" ]; then
  echo "체크아웃한 커밋이 $sha 가 아닙니다." >&2
  exit 1
fi
# 조건문 안에서 바로 실행하면 git status가 실패해도 변경이 없는 것으로 보고 넘어간다.
changes=$(git status --porcelain)
if [ -n "$changes" ]; then
  echo "커밋하지 않은 변경이 있어 이미지를 만들지 않습니다." >&2
  exit 1
fi

image="$name:$sha"
digest() { docker buildx imagetools inspect "$image" --format '{{.Manifest.Digest}}'; }

if found=$(digest 2>&1); then
  result="이미 있음"
elif [[ $found == *"not found"* ]]; then
  # provenance를 끄면 이미지 하나가 저장소에서 버전 하나만 차지한다.
  docker buildx build --platform linux/amd64 --provenance=false --load -t "$image" .
  docker push --quiet "$image" > /dev/null
  found=$(digest)
  result="올림"
else
  echo "이미지 저장소를 확인하지 못했습니다: $found" >&2
  exit 1
fi

if [[ ! $found =~ ^sha256:[0-9a-f]{64}$ ]]; then
  echo "digest 형식이 아닙니다: $found" >&2
  exit 1
fi

echo "digest=$found" >> "${GITHUB_OUTPUT:-/dev/null}"
echo "api $result: 커밋 $sha, $found" | tee -a "${GITHUB_STEP_SUMMARY:-/dev/null}"

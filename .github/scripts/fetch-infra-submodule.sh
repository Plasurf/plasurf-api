#!/usr/bin/env bash
# plasurf-infra(비공개 서브모듈) 하나만 읽기 전용 배포 키로 받는다. ci.yml과 deploy-service.yml이 함께 쓴다.
# 환경 변수: DEPLOY_KEY(시크릿 PLASURF_INFRA_DEPLOY_KEY), RUNNER_TEMP
set -euo pipefail

cd "$(git rev-parse --show-toplevel)"
key="$RUNNER_TEMP/plasurf-infra-key"
known="$RUNNER_TEMP/plasurf-infra-known-hosts"
# 성공하든 실패하든 스크립트가 끝나면 키 파일을 지운다.
trap 'rm -f "$key"' EXIT
if [ -z "${DEPLOY_KEY:-}" ]; then
  echo "PLASURF_INFRA_DEPLOY_KEY 시크릿이 없다. 포크 PR이면 시크릿을 받지 못한다." >&2
  exit 1
fi
(umask 077 && printf '%s\n' "$DEPLOY_KEY" > "$key")
# github.com 호스트 키를 고정한다. 출처: gh api meta --jq '.ssh_keys[]' (https://api.github.com/meta), 2026-12-10에 받음.
# GitHub가 호스트 키를 바꾸면 이 값도 같은 출처에서 다시 받는다.
cat > "$known" <<'EOF'
github.com ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl
github.com ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBEmKSENjQEezOmxkZMy7opKgwFB9nkt5YRrYMjNuG5N87uRgg6CLrbo5wAdT/y6v0mKV0U2w0WZ2YB/++Tpockg=
github.com ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABgQCj7ndNxQowgcQnjshcLrqPEiiphnt+VTTvDP6mHBL9j1aNUkY4Ue1gvwnGLVlOhGeYrnZaMgRK6+PKCUXaDbC7qtbW8gIkhL7aGCsOr/C56SJMy/BCZfxd1nWzAOxSDPgVsmerOBYfNqltV9/hWCqBywINIR+5dIg6JTJ72pcEpEjcYgXkE2YEFXV1JHnsKgbLWNlhScqb2UmyRkQyytRLtL+38TGxkxCflmO+5Z8CSSNY7GidjMIZ7Q4zMjA2n1nGrlTDkzwDCsw+wqFPGQA179cnfGWOWRVruj16z6XyvxvjJwbz0wQZ75XK5tKSb7FNyeIEs4TT4jk+S4dhPeAUC5y+bDYirYgM4GC7uEnztnZyaVWQ7B381AK4Qdrwt51ZqExKbQpTUNn+EjqoTwvqNj4kqx5QUCI0ThS/YkOxJCXmPUWZbhjpCg56i+2aB6CmK2JGhn57K5mj0MNdBXA4/WnwH6XoPWJzK5Nyu2zB3nAZp+S5hpQs+p1vN1/wsjk=
EOF
# .gitmodules는 https 그대로 두고, 이 실행의 로컬 설정에서만 SSH 주소로 바꾼다.
git submodule init plasurf-infra
git config submodule.plasurf-infra.url git@github.com:Plasurf/plasurf-infra.git
GIT_SSH_COMMAND="ssh -i $key -o IdentitiesOnly=yes -o UserKnownHostsFile=$known -o StrictHostKeyChecking=yes" \
  git submodule update plasurf-infra

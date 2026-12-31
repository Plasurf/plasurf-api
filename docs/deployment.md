# 운영 배포와 롤백

회원 API(`plasurf-api`)와 이미지 처리기(`media-processor`)의 배포 절차다. 둘 다 `asia-northeast3`에 있다. 정책의 기준은 plasurf-docs `infrastructure/operations.md` "배포와 롤백"이다.

이미지 처리기는 회원 API와 같은 이미지(`api:<커밋 SHA>`)를 `mediaprocessor` 프로필로 띄운다. 프로필은 plasurf-infra가 서비스 설정으로 정하고, 배포는 이미지만 바꾼다.

## 흐름

1. 작업 PR은 `dev`에 병합한다. `dev`에서는 CI만 돈다.
2. 릴리스 PR(`dev` → `main`)을 **머지 커밋**으로 병합한다. squash나 rebase로 합치면 `main`에 `dev`와 다른 새 커밋이 생겨 두 브랜치의 기록이 갈라지고, 다음 릴리스 PR에 이미 반영한 커밋이 다시 나오거나 충돌한다.
3. `main`의 "이미지" 워크플로가 끝나면 병합 커밋에 상태 `이미지 digest`가 있는지 확인한다([README.md](../README.md) "이미지 올리기").
4. 그 병합 커밋에 `vX.Y.Z` 태그를 붙여 push한다. 워크플로 두 개가 각각 시작되어 승인 요청이 서비스마다 하나씩 생긴다.

   | 워크플로 | 파일 | 서비스 |
   |---|---|---|
   | 회원 API 배포 | `.github/workflows/deploy.yml` | `plasurf-api` |
   | 이미지 처리기 배포 | `.github/workflows/deploy-media-processor.yml` | `media-processor` |

   두 파일은 `.github/workflows/deploy-service.yml`을 부른다. 아래 5~7단계는 실행마다 따로 진행한다.


   ```bash
   git fetch origin
   git tag v1.0.0 <main의 병합 커밋>
   git push origin v1.0.0
   ```

5. `verify` 작업이 `.github/scripts/verify-release.sh`로 확인한다. 하나라도 아니면 승인을 받기 전에 멈춘다.
   - 태그가 `vX.Y.Z` 형식이고 커밋이 `main`에 있다.
   - 그 커밋의 `main` push "이미지" 워크플로(필수 검사 포함)가 성공했다. 병합 커밋을 통해 `main`에 들어온 `dev`의 커밋은 `main`에서 돈 실행이 없어 멈춘다.
   - `github-actions[bot]`이 커밋 상태 `이미지 digest`를 적었다. 배포 때 새로 빌드하지 않는다.
   - `production` 환경이 있고, 필수 승인자가 있고, `v*` 태그만 허용한다. 환경이 없는 채로 배포 작업이 돌면 GitHub가 보호 없는 환경을 만들어 승인 없이 배포되기 때문이다.
6. 승인자가 요약을 보고 서비스마다 승인하거나 거절한다. 승인한 서비스만 배포되므로 하나만 승인해도 된다. **배포하지 않을 쪽은 거절한다.** 기다리게 두면 다음 태그의 같은 서비스 배포가 시작하지 못한다.
7. `deploy` 작업이 `.github/scripts/deploy.sh`로 배포한다. 저장소의 `api:<커밋 SHA>`가 기록한 digest와 다르면 멈춘다. 새 리비전이 준비되면 트래픽 100%를 옮긴다. 준비되지 못하면 실패로 끝나고 이전 리비전이 계속 받는다.

배포는 서비스마다 한 번에 하나만 돌고 도는 배포는 취소하지 않는다. 같은 서비스의 앞 실행이 끝나거나 거절될 때까지 다음 태그는 기다린다. 다른 서비스의 배포는 기다리지 않는다. GitHub는 대기 실행을 하나만 남기므로 태그를 연달아 붙이면 중간 것은 취소된다.

## 승인자가 볼 것

`verify` 작업의 요약에 서비스 이름, 태그, 커밋과 제목, CI, digest, DB 버전, 직전 배포가 있다.

- **DB 버전**은 태그 커밋과 직전에 성공한 배포 커밋이 가리키는 plasurf-infra의 가장 큰 마이그레이션 번호다. 둘이 다르거나 직전 배포가 없으면, plasurf-infra의 마이그레이션이 그 번호까지 성공한 것을 확인하고 승인한다. 워크플로는 이를 자동으로 확인하지 않는다.
  - 번호가 같아도 그 뒤에 실패하거나 중단된 배포가 있으면 운영 DB의 버전을 확인한다. 마이그레이션은 성공하고 앱 배포만 실패했을 수 있다.
  - 회원 API는 시작할 때 엔티티와 테이블을 비교하므로 컬럼이 없으면 새 리비전이 뜨지 않는다. 함수나 인덱스가 빠진 것은 이 비교로 잡지 못한다.
  - 번호가 없는 `afterMigrate` 스크립트만 바뀐 경우는 버전에 드러나지 않는다.
- **직전 배포**는 그 서비스의 워크플로에서 마지막으로 성공한 태그 실행이다(다시 실행한 것은 다시 시작한 시각으로 비교한다). 손으로 롤백했다면 지금 트래픽을 받는 버전과 다를 수 있다.
- 두 서비스는 같은 `production` 환경을 쓴다. 그래서 GitHub 환경 화면의 "현재 배포"에는 마지막에 배포한 서비스만 보인다.

## 롤백

`deploy` 작업의 요약에 롤백 대상 리비전과 명령이 있다. Cloud Run 권한이 있는 사람이 운영 프로젝트를 지정해 실행한다.

서비스마다 따로 롤백한다.

```bash
# 회원 API
gcloud run services update-traffic plasurf-api --region asia-northeast3 --to-revisions <롤백 대상>=100 --project <운영 프로젝트>
# 이미지 처리기
gcloud run services update-traffic media-processor --region asia-northeast3 --to-revisions <롤백 대상>=100 --project <운영 프로젝트>
```

- 도는 배포가 없을 때 한다. 배포가 도는 중에 롤백하면 그 배포가 트래픽을 다시 새 리비전으로 옮길 수 있다.
- 배포가 중간에 끊겼으면 그 실행의 로그와 요약에 적힌 "배포 전 리비전"으로 되돌린다. 다시 실행하기 전에 적어 둔다. 다시 실행하면 그때 받는 리비전이 새 기준이 된다.
- 요약에 명령이 없으면(첫 배포, 트래픽이 나뉘어 있던 경우) `gcloud run revisions list --service <서비스 이름>`으로 대상을 고른다.
- 롤백하면 트래픽이 그 리비전에 고정된다. 다음 배포가 다시 새 리비전으로 옮긴다.
- DB 마이그레이션은 되돌아가지 않는다. 이전 버전이 지금 스키마에서 동작하는지 먼저 확인한다.

## 긴급 수정

운영에 바로 반영해야 하는 수정의 절차다. 복구가 급하면 이전 정상 리비전으로 먼저 [롤백](#롤백)한다.

1. 현재 운영 태그와 `main` 사이에 배포하지 않은 변경이 있는지 확인한다.

   ```bash
   git fetch origin --tags
   git log --oneline <운영 태그>..origin/main
   ```

2. 수정해서 `main`에 PR로 반영한다.
   - 배포하지 않은 변경이 없으면 `main`에서 수정 브랜치를 만든다.
   - 있으면 현재 운영 태그에서 수정 브랜치를 만들어 수정의 동작을 확인하고, 이번 배포에 넣을 범위를 검토한 뒤 `main`에 반영한다. 함께 배포할 수 없는 변경은 `main`에서 되돌리는 PR을 먼저 적용하고 긴급 수정 이미지를 빌드한다.
   - 되돌린 변경은 다음 릴리스 PR을 합쳐도 `main`에 다시 들어오지 않는다. 그 변경을 배포할 때는 되돌린 커밋을 `main`에서 다시 되돌린다.
3. `main`의 검사와 이미지 등록이 끝나면 새 태그를 붙이고 위 "흐름"대로 승인받는다.
4. 수정 사항은 `dev`에도 바로 반영한다. 2단계에서 되돌린 변경이 있으면 `main`을 `dev`에 병합하지 말고, 최신 `dev`에서 만든 브랜치에 수정 커밋만 cherry-pick해 PR을 올린다. `main`을 병합하면 되돌리기도 함께 들어와 `dev`에서 그 변경이 사라진다.

## 필요한 GitHub 설정

이미지 올리기의 비밀값과 변수([README.md](../README.md) "이미지 올리기")는 `main`에서 이미지를 만드는 워크플로가 `dev`에 병합된 뒤, 첫 릴리스 PR 전에 등록한다. `main`에는 머지 커밋만 허용하는 룰셋을 권한다.

아래는 첫 태그를 붙이기 전에 이 순서로 한다.

1. `production` 환경을 만든다. 필수 승인자를 지정하고, 자기 승인 방지는 끄고, 배포 ref는 태그 `v*` 하나만 허용한다. 관리자의 보호 규칙 우회(`Allow administrators to bypass configured protection rules`)도 끈다. 켜져 있으면 승인자가 아닌 관리자가 승인 없이 배포를 진행할 수 있고, `verify`는 이 옵션을 확인하지 않는다.
2. `v*` 태그 규칙을 만든다. 정한 사람만 만들 수 있고 이동과 삭제를 막는다. 배포 워크플로와 스크립트는 태그가 가리키는 커밋의 것이 돌기 때문이다.
3. infra에서 회원 API를 켠 뒤 `production` 환경의 비밀값 `GCP_DEPLOY_ACCOUNT`를 등록한다.

| 이름 | 종류 | 쓰는 작업 |
|---|---|---|
| `PLASURF_INFRA_DEPLOY_KEY` | 저장소 비밀값 (CI와 같음) | `verify` |
| `GCP_WORKLOAD_IDENTITY_PROVIDER` | 저장소 비밀값 (이미지 올리기와 같음) | `deploy` |
| `GCP_IMAGE_REPOSITORY` | 저장소 비밀값 (이미지 올리기와 같음) | `deploy` |
| `GCP_DEPLOY_ACCOUNT` | `production` 환경 비밀값 | `deploy` |

## plasurf-infra에서 준비할 것

- Cloud SQL을 적용하고 마이그레이션을 실행한다.
- 비밀값을 등록한 뒤 `enable_api`로 `plasurf-api` 서비스를 만든다. 처음 쓸 `api_image`는 이 레포의 `image.yml`이 올린 이미지다.
- `enable_github_actions`가 켜져 있으면 배포 계정이 함께 생긴다. 값은 `terraform output github_deploy_accounts`로 본다.
- 이미지 처리기는 `plasurf_media` 역할과 마이그레이션을 먼저 적용한 뒤 `enable_media_processor`로 만든다. 켜기 전에 처리기 배포를 승인하면 서비스가 없어 아무것도 바꾸기 전에 실패한다. 처리기의 배포 권한은 회원 API의 배포 계정에 있다.
- 배포 계정은 이 레포의 `production` 환경 작업만 쓸 수 있다. 환경 이름을 바꾸면 infra의 허용 조건도 바꾼다.

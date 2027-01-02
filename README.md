# plasurf-api

Plasurf 회원 API 서버. Java 25, Spring Boot 4.2.0, Gradle.

관리자 API는 별도 레포가 맡는다. DB 스키마(마이그레이션)와 주기 작업(worker)은 plasurf-infra 레포가 맡는다. 근거: plasurf-docs `design/system-architecture.md` "요청과 권한", `projects/plasurf-infra.md` "책임"

## 이 레포가 만드는 것

이미지 하나를 실행 프로필로 나눠 두 가지로 띄운다. 근거: plasurf-docs `infrastructure/deployment.md` "실행 환경"

| 프로필 | 배포 형태 | 하는 일 |
|---|---|---|
| `api` | Cloud Run 서비스 | `api.plasurf.com` 회원 API. 웹이 호출한다 |
| `mediaprocessor` | Cloud Run 서비스 (내부 전용) | Pub/Sub 푸시를 받아 업로드된 이미지를 처리한다 |

프로필마다 싣는 빈이 다르다.

- `api`(프로필이 없어도 같다)는 `mediaprocessor` 패키지를 뺀 전부를 싣는다(`MemberApiBeans`).
- `mediaprocessor`는 `mediaprocessor` 패키지와 골라 적은 공통 빈만 싣는다(`MediaProcessorBeans`). DB 접속 정보(`DB_URL`, `DB_USERNAME`, `DB_PASSWORD`)와 버킷 이름(`PLASURF_STORAGE_UPLOADS_BUCKET`, `PLASURF_STORAGE_MEDIA_BUCKET`)만으로 뜨고, HMAC 키, 메일, 소셜 로그인, 서명 설정이 필요 없다. 버킷 이름이 비어 있으면 시작하지 않는다. 회원 API 경로는 404다. `POST /events/storage`로 업로드 완료 알림(Pub/Sub 푸시)을 받는다.
- `mediaprocessor`는 JPA를 쓰지 않고 DB 연결을 최대 2개 연다(plasurf-docs `infrastructure/postgresql.md` "연결 풀과 예산").
- 두 프로필을 함께 켜지 않는다. 함께 켜면 회원 API가 실리지 않는다.

## 시작

```bash
git clone --recurse-submodules https://github.com/Plasurf/plasurf-api.git
cd plasurf-api
./gradlew build
```

`plasurf-docs/`나 `plasurf-infra/`가 비어 있으면 `git submodule update --init`. 둘 다 private 레포라 접근 권한이 필요하다.

- 테스트는 Docker가 필요하다. Testcontainers가 PostgreSQL을 띄우고 `plasurf-infra/migrations/sql`을 Flyway로 적용한다(아래 "DB").
- 이미지 변환 테스트는 `Dockerfile`의 `image-tools` 단계를 빌드해 그 안의 libvips를 쓴다. 처음에는 패키지를 받느라 더 걸린다. 로컬에 libvips를 설치하지 않는다.

## 실행

로컬 DB를 먼저 띄운다.

```bash
cp .env.example .env   # 비밀번호 칸 세 개를 채운다 (아래)
docker compose run --rm migrate
```

- 비밀번호는 영문과 숫자로만 만든다. 예: `openssl rand -hex 16`. `.env`는 docker compose와 셸(`. ./.env`)이 같이 읽는데, `;`, 공백, `$`, 따옴표 같은 문자는 둘이 다르게 읽는다.
- `docker compose run --rm migrate`는 postgres를 띄워 준비될 때까지 기다린 뒤, 마이그레이션을 적용하고 끝난다. postgres는 계속 떠 있다. 종료 코드가 0이 아니면 마이그레이션이 실패한 것이니 앱을 띄우지 않는다.
- plasurf-infra 서브모듈을 올린 뒤에도 같은 명령으로 새 마이그레이션을 적용한다.
- 같은 명령이 로컬 확인용 예시 동의 문서 세 개(이용약관, 개인정보 수집 및 이용, 위치정보 이용약관)도 넣는다. 가입에는 이용약관과 개인정보 수집 및 이용이 모두 적용 중이어야 하고, 하나라도 없으면 503이다. 위치정보 이용약관은 가입에 필요하지 않고, 현재 위치 기능을 쓰기 전에 `/api/v1/me/location-consent`로 받는다. **이미 로컬 DB가 있어도 `docker compose run --rm migrate`를 다시 실행해야 한다.**

앱은 `.env`의 `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`로 접속한다.

- 회원 API는 `http://127.0.0.1:8080/api/v1` 아래에 있다. 로컬 웹(`http://127.0.0.1:3000`)과 호스트를 `127.0.0.1`로 맞춘다.
- 로컬 웹은 Chrome으로 연다. Safari 27.2(macOS 26.7)는 로컬 `http` 주소의 `Secure` 쿠키를 다음 요청에 보내지 않아 가입과 로그인 유지가 되지 않는다(2026-12-24 확인).
- 웹이 부를 수 있는 출처는 `.env`의 `PLASURF_ALLOWED_ORIGINS`(쉼표로 여러 개)다. 줄을 지우면 운영 값 `https://plasurf.com`만 허용한다. 설정은 `application-api.yml`의 `plasurf.allowed-origins`.
- 소셜 로그인이 결과를 보낼 웹 주소는 `PLASURF_WEB_BASE_URL`, 공급자가 돌아올 콜백 기준 주소는 `PLASURF_OAUTH_CALLBACK_BASE_URL`이다(스킴://호스트[:포트]).
- 구글, 카카오, 네이버 로그인은 앱 키 `PLASURF_OAUTH_GOOGLE_CLIENT_ID`, `PLASURF_OAUTH_GOOGLE_CLIENT_SECRET`, `PLASURF_OAUTH_KAKAO_CLIENT_ID`, `PLASURF_OAUTH_KAKAO_CLIENT_SECRET`, `PLASURF_OAUTH_NAVER_CLIENT_ID`, `PLASURF_OAUTH_NAVER_CLIENT_SECRET`을 `.env`에 둔다. 키가 없는 공급자는 시작이 `503 OAUTH_START_UNAVAILABLE`이다. 공급자 콘솔에 콜백 주소를 등록한다. 운영은 `https://api.plasurf.com/api/v1/auth/oauth/{provider}/callback`, 로컬은 `PLASURF_OAUTH_CALLBACK_BASE_URL` 뒤에 `/api/v1/auth/oauth/{provider}/callback`이다(`{provider}`는 `google`, `kakao`, `naver`). 카카오는 앱 설정에서 OpenID Connect를 켠다.

인증 코드 메일은 Mailpit으로 받는다. 앱을 띄우기 전에 켜고, 받은 메일은 `http://localhost:8025`에서 본다.

운영은 Resend API로 보낸다(`PLASURF_MAIL_SENDER=resend`, `PLASURF_RESEND_API_KEY`). 이렇게 두면 로컬에서도 실제 메일이 나간다.

```bash
docker compose up -d mailpit
```

동의 문서 원문은 가짜 저장소에서 읽는다. 가입 화면에서 문서를 열려면 켠다. 예시 원문은 켤 때 읽는다(아래 "동의 문서 원문").

```bash
docker compose up -d storage
```

```bash
set -a; . ./.env; set +a
./gradlew bootRun --args='--spring.profiles.active=api'
```

- 이미지 처리(`mediaprocessor`)는 변환 도구(libvips)가 있어야 해서 `bootRun`이 아니라 아래 Docker 이미지로 실행하고, 프로필에 `mediaprocessor`를 넣는다.
- 로컬 비밀값을 쓸 때는 `api,local`로 실행한다(아래 "비밀값").
- Docker: `docker build -t plasurf-api .` 후 `docker run -e DB_URL=... -e DB_USERNAME=... -e DB_PASSWORD=... plasurf-api --spring.profiles.active=api`
- `mediaprocessor`로 띄울 때는 `-e PLASURF_STORAGE_UPLOADS_BUCKET=... -e PLASURF_STORAGE_MEDIA_BUCKET=...`를 더하고 `--spring.profiles.active=mediaprocessor`를 준다.
  - 공용 장소 사진까지 처리하려면 처리기 전용 계정으로 띄운다. 회원 API 계정(`plasurf_member`)은 `place_photo_uploads`를 읽기만 해서 장소 사진 알림에 503을 답한다. 이름과 권한은 plasurf-infra의 운영 계정과 같다. 비밀번호를 정해 아래처럼 만들고 `DB_USERNAME`, `DB_PASSWORD`에 준다.

    ```bash
    docker compose exec -T postgres psql -U postgres -d plasurf -c "CREATE ROLE plasurf_media LOGIN PASSWORD '<비밀번호>'; GRANT SELECT, UPDATE ON media, place_photo_uploads TO plasurf_media; GRANT INSERT ON media_deletion_jobs TO plasurf_media;"
    ```

- DB를 멈출 때는 `docker compose stop`. 계정을 다시 만들려면 `docker compose down -v`로 데이터를 지우고 `docker compose run --rm migrate`부터 다시 한다. 계정은 데이터 폴더를 처음 만들 때만 만든다.

### 로그 형식

- 두 프로필 모두 표준 출력에 한 줄 JSON으로 남긴다. 필드는 `time`, `severity`, `message`, `logger`, `thread`이고, 요청 안에서는 `requestId`(`X-Request-Id`와 같은 값), 형식이 맞는 `traceparent` 헤더가 있으면 `logging.googleapis.com/trace`(추적 ID), 예외가 있으면 `stack_trace`가 붙는다. `message`와 `stack_trace`는 각각 40,000자에서 자른다(Cloud Logging은 한 건에 256KiB까지 받는다). 형식은 `common/log/CloudLoggingFormatter`다.
- 로컬에서 글자 로그로 보려면 `.env`에 `LOGGING_STRUCTURED_FORMAT_CONSOLE=`처럼 값을 비워 둔다(`.env.example`에 있는 줄). 이미 만든 `.env`에는 이 줄을 직접 더한다. JSON으로 되돌릴 때는 줄을 지우고 새 셸에서 실행하거나 `unset LOGGING_STRUCTURED_FORMAT_CONSOLE`을 한다. Docker로 띄울 때는 `-e LOGGING_STRUCTURED_FORMAT_CONSOLE=`을 준다.

### 지표

두 프로필 모두 지표를 OTLP(protobuf)로 Google Telemetry API(`https://telemetry.googleapis.com/v1/metrics`)에 보낸다. **기본은 꺼짐이다.** 근거: plasurf-docs `infrastructure/operations.md` "앱에서 보내는 지표", "수집 방식".

| 환경 변수 | 값 |
|---|---|
| `PLASURF_METRICS_ENABLED` | `true`일 때만 보낸다. 기본 `false`. 빈 문자열로 두면 앱이 시작하지 않는다 |
| `PLASURF_METRICS_PROJECT_ID` | 지표를 받을 프로젝트(`gcp.project_id`). 켰는데 비면 시작하지 않는다 |
| `PLASURF_METRICS_LOCATION` | 리전(`cloud.region`). 켰는데 비면 시작하지 않는다 |

- 연결 풀 지표는 `hikaricp.connections.active`, `.pending`, `.acquire`(`.acquire.max` 포함), `.timeout`이고 라벨은 `pool`이다.
- 업무 지표는 누적 횟수이고, 라벨 조합을 시작할 때 0으로 만든다. `realm`은 `MEMBER`다.

  | 지표 | 라벨 | 세는 때 |
  |---|---|---|
  | `plasurf.mail.sends` | `realm`, `purpose`, `result` | 발송 접수 결과가 정해진 때 |
  | `plasurf.mail.rate_limited` | `realm`, `purpose` | 서비스 요청 한도로 보내지 않은 때 |
  | `plasurf.mail.provider_limit_exceeded` | `realm`, `purpose`, `limit_type` | Resend가 발송 한도 초과(`429`)로 거절한 때 |
  | `plasurf.login.blocks` | `realm`, `scope` | 새 차단이 커밋된 때. 이미 차단된 시도는 세지 않는다 |
  | `plasurf.oauth.interruptions` | `stage` | 소셜 로그인이 DB 오류로 중단된 때 |
  | `plasurf.media.conversion_failures` | `code` | 이미지 처리기가 `FAILED`를 저장한 때. 처리기만 보낸다 |

- 다른 지표는 만들지 않는다. 더하려면 `application.yml`의 `management.metrics.enable`에 적는다.
- 리소스 속성은 `gcp.project_id`, `cloud.region`, `cloud.platform=gcp_cloud_run`, `service.name`(`plasurf-api`, `media-processor`), `service.instance.id`(시작할 때 만든 UUID)와 Micrometer가 더하는 `telemetry.sdk.*` 셋이다.
- 60초마다 보내고 끌 때 한 번 더 보낸다. 값은 누적이라 실패해도 다시 보내지 않는다. 전송은 토큰 발급부터 2초에 끊고, 실패하면 `지표를 보내지 못했다: reason=...` 경고 한 줄만 남긴다. 200이어도 일부 값을 거절했으면 `reason=PARTIALLY_REJECTED`다.
- 인증은 실행 환경의 서비스 계정(ADC, 범위 `monitoring.write`)이다. 토큰은 위 기본 주소로만 보낸다.

## DB

PostgreSQL 18. 스키마의 원본은 plasurf-infra 레포의 `migrations/sql`이고, 이 레포는 서브모듈(`plasurf-infra/`)로 받는다. 서브모듈 커밋이 이 레포가 따르는 스키마 버전이다. 이 레포에는 마이그레이션 파일을 두지 않는다.

| 계정 | 쓰는 곳 | 권한 |
|---|---|---|
| `plasurf_migrate` | 로컬 `migrate` 컨테이너, 테스트의 Flyway | DB 소유자. 스키마 변경 |
| `plasurf_member` | 앱 | 회원 백엔드 쓰기 범위만. 관리자 테이블은 읽지도 못한다 |

- 회원 계정 권한은 [docker/postgres/flyway-callbacks/afterMigrate__member_grants.sql](docker/postgres/flyway-callbacks/afterMigrate__member_grants.sql)에 테이블 단위로 적었다. 근거는 plasurf-docs `infrastructure/postgresql.md` "접근과 권한"이다. plasurf-infra에 역할 정의가 생기면 그쪽으로 바꿀 임시 정의다.
- 앱은 테이블을 만들거나 바꾸지 않는다(`ddl-auto: validate`). 운영 마이그레이션은 plasurf-infra의 migrate Job이 한다.
- Spring을 띄우는 테스트는 `@Import(PostgresTestDatabase.class)`를 붙인다. 컨테이너는 테스트 실행 한 번에 하나만 뜬다.
- PostgreSQL 이미지 digest는 `docker-compose.yml`과 `PostgresTestDatabase`에 같이 적혀 있다. 올릴 때 둘 다 바꾼다.

## 동의 문서 원문

`GET /api/v1/consent-documents/{code}/{version}`은 `consent_document_versions` 행을 찾고, 행의 `content_key`로 저장소의 `legal` 버킷에서 파일을 읽는다. 파일이 없거나 `content_hash`(파일 바이트 그대로의 SHA-256)와 다르거나 1 MiB를 넘으면 503이다. 운영은 Cloud Storage와 실행 환경의 서비스 계정을 쓰고, 로컬은 `docker-compose.yml`의 `storage`를 쓴다.

로컬 확인용 예시 문서 세 개는 [docker/local-consents](docker/local-consents)에 있다. 행은 `migrate`가 넣고 원문은 `storage`가 시작할 때 `legal` 버킷으로 읽는다. 내용은 실제 약관이 아니다. `storage`, DB, 앱이 떠 있으면 바로 읽는다.

```bash
curl -i http://127.0.0.1:8080/api/v1/consent-documents/termsOfService/2026-01-01
```

다른 문서 한 건을 더 넣어 읽으려면 다음과 같이 한다.

```bash
printf '# 예시 약관\n\n로컬 확인용이다.\n' > /tmp/example.md
curl -X POST 'http://127.0.0.1:4443/upload/storage/v1/b/legal/o?uploadType=media&name=example%2Fv1.md' -H 'Content-Type: text/markdown' --data-binary @/tmp/example.md
docker compose exec -T postgres psql -U postgres -d plasurf -c "INSERT INTO consent_document_versions (consent_code, version, title, content_key, content_hash, published_at, effective_at) VALUES ('example', 'v1', '예시 약관', 'example/v1.md', decode('$(shasum -a 256 /tmp/example.md | cut -d' ' -f1)', 'hex'), now(), '2099-01-01')"
curl -i http://127.0.0.1:8080/api/v1/consent-documents/example/v1
```

- 가입의 필수 동의는 `termsOfService`, `privacy` 두 코드만이다. 종류마다 `effective_at`이 지난 버전 중 가장 늦은 것을 쓴다. 다른 코드의 문서는 가입에 영향을 주지 않는다. 근거: plasurf-docs `design/data-model.md` "동의 문서 종류"
- 저장소 주소가 실제 Cloud Storage(`https://storage.googleapis.com`)가 아니면 토큰을 보내지 않는다.

## 공용 장소 사진 주소

장소 응답의 사진 `url`은 설정에 따라 다르다. 운영은 Cloud Storage `media` 버킷의 5분짜리 서명 주소(HMAC 키)를 쓴다.

| 설정 상태 | 동작 |
|---|---|
| `PLASURF_STORAGE_MEDIA_BUCKET`, `PLASURF_STORAGE_HMAC_ACCESS_ID`, `PLASURF_STORAGE_HMAC_SECRET`이 모두 있음 | 서명 주소 |
| 키 ID와 비밀값이 모두 없음 | `PLASURF_PLACE_PHOTO_BASE_URL` 뒤에 객체 키를 붙인다(로컬 확인용). 기준 주소도 없으면 `photo`는 `null` |
| 키 ID와 비밀값 중 하나만 있음, 또는 키는 있는데 버킷이 없음 | 앱이 시작하지 않는다 |
| 서명 설정 셋과 기준 주소가 함께 있음 | 앱이 시작하지 않는다 |

## 회원 이미지 업로드와 미리보기

업로드 발급은 `uploads` 버킷의 10분짜리 `PUT` 서명 주소를, 미리보기는 `media` 버킷의 5분짜리 서명 주소를 준다. 키는 공용 장소 사진과 같다. 올린 이미지는 `mediaprocessor`가 업로드 완료 알림을 받아 처리하기 전까지 `pending`이다. 로컬의 가짜 저장소는 알림을 보내지 않는다. 발급은 계정마다 직전 60분에 60회까지이고 넘으면 `429 MEDIA_UPLOAD_RATE_LIMITED`와 `Retry-After`를 준다.

`mediaprocessor`는 알림의 원본을 받아 검사하고 WebP로 바꿔 저장한 뒤 상태를 반영한다. 실행 이미지에 든 libvips를 별도 프로세스로 실행한다. 받는 형식과 상한, 결과 기준은 plasurf-docs `policies/product-policy.md` "이미지 업로드와 변환"을 따른다. 촬영 방향대로 돌려 저장하고 색은 sRGB로 바꾸며, 메타데이터는 남기지 않는다. 관리자가 올린 공용 장소 사진(`places/{uploadId}`)도 같은 방식으로 처리해 `place_photo_uploads`에 반영한다.

| 설정 상태 | 동작 |
|---|---|
| HMAC 키, `PLASURF_STORAGE_MEDIA_BUCKET`, `PLASURF_STORAGE_UPLOADS_BUCKET`이 모두 있음 | 서명 주소 |
| 키가 없음(로컬 기본) | 발급과 미리보기만 503. 상태 조회는 된다 |
| 키는 있는데 `uploads` 버킷이 없거나 이름에 `/`나 `:`가 있음 | 앱이 시작하지 않는다 |

## 신고 증빙 사진

사진이 붙은 프로필, 게시글, 대표 리뷰를 처음 신고하면 표시용 사진을 `media` 버킷에서 `evidence` 버킷으로 복사하고, 사본의 키를 신고 스냅샷에 담는다. 같은 버전의 스냅샷이 이미 있으면 복사하지 않는다. 저장소 안에서 복사하므로 앱은 사진을 내려받지 않는다. 인증은 실행 환경의 서비스 계정이고 HMAC 키는 쓰지 않는다. 근거: plasurf-docs `design/data-lifecycle.md` "신고 접수와 증빙 정리"

| 설정 상태 | 동작 |
|---|---|
| `PLASURF_STORAGE_MEDIA_BUCKET`, `PLASURF_STORAGE_EVIDENCE_BUCKET`이 모두 있음 | 복사하고 접수한다 |
| 하나라도 없음(로컬 기본) | 사진이 붙은 대상의 첫 신고만 503. 사진이 없는 대상은 접수한다 |
| `evidence` 버킷 이름에 `/`나 `:`가 있음 | 앱이 시작하지 않는다 |

- 사진 전체를 합쳐 10초 안에 복사하지 못하거나, 한 인스턴스에서 이미 4건을 복사하고 있거나, 복사를 시작한 지 1분 안에 저장하지 못하면 503이고 접수하지 않는다.
- 접수되지 않은 사본은 `media_deletion_jobs`에 등록한다. 커밋 결과를 모르는 실패에서는 접수됐을 수 있어 등록하지 않는다.
- 사본을 실제로 지우는 worker는 아직 없다(2026-12-28). 등록한 사본, 등록하지 못한 사본, 서버 중단으로 놓친 사본이 모두 버킷에 남는다. 운영에 버킷과 권한을 넣기 전에 삭제 작업을 실행하는 worker와, 스냅샷에 연결되지 않은 사본을 찾아 지우는 worker가 있는지 확인한다.
- 서비스 계정에는 `media` 객체 읽기와 `evidence` 객체 생성 권한이 필요하다.

## 레포 구조

```
plasurf-api/
├── src/main/java/com/plasurf/api/
│   ├── MemberApiBeans, MediaProcessorBeans  프로필마다 싣는 빈 (위 "이 레포가 만드는 것")
│   ├── auth/ profile/ place/ ...   기능 도메인 9개 (아래 표)
│   ├── mediaprocessor/             이미지 처리
│   ├── common/                     도메인과 무관한 공통 코드 (오류 응답, 요청 ID, 로그 형식, 요청 출처, 토큰)
│   ├── infra/                      외부 연동 (mail, metrics, oauth, storage)
│   └── config/                     Spring 설정
├── src/main/resources/             application.yml과 프로필별 yml
├── src/test/java/.../architecture/ 패키지 의존 규칙 테스트 (ArchUnit)
├── docs/                           코드와 테스트 작성 기준
├── plasurf-docs/                   API 계약, 정책, 설계 문서 (git 서브모듈, 읽기만)
├── plasurf-infra/                  DB 마이그레이션 원본 (git 서브모듈, 읽기만)
├── docker/postgres/                로컬과 테스트 DB의 계정 생성 스크립트와 회원 계정 권한
├── docker/local-consents/          로컬 확인용 예시 동의 문서(원문과 행을 넣는 SQL)
├── docker-compose.yml              로컬 DB, 메일, 가짜 저장소
├── .github/                        CI와 이미지 올리기 워크플로, PR 리뷰 스크립트, PR 템플릿, 이슈 템플릿, CODEOWNERS
├── .claude/skills/                 Claude Code 스킬: pr-write(PR 본문), pr-review(로컬 리뷰)
├── REVIEW.md                       PR 리뷰 규칙 (R-01~R-12)
└── Dockerfile
```

### 기능 도메인

각 도메인 폴더 안은 `controller`, `service`, `repository`, `entity`, `dto`로 나눈다. API 계약은 `plasurf-docs/design/api/openapi/member/`의 파일이다.

| 패키지 | 맡는 기능 | 계약 파일 |
|---|---|---|
| `auth` | 가입, 로그인, OAuth, 토큰 갱신, 프로필 전환, 비밀번호 재설정, 탈퇴와 복구, 현재 위치 이용 동의 | `signup`, `authentication`, `account-recovery`, `location-consent` |
| `profile` | 프로필 생성과 삭제, 사용자명, 기본 프로필, 프로필 조회 | `profiles` |
| `place` | 장소 검색, 지도, 상세 | `places` |
| `record` | 내 장소 기록(저장)과 대표 리뷰 | `records` |
| `post` | 게시글 작성과 조회 | `posts-and-feeds` |
| `feed` | 홈 피드, 탐색 목록 | `posts-and-feeds` |
| `social` | 팔로우, 친한 친구, 차단, 알림 | `social` |
| `report` | 신고 | `reports` |
| `media` | 이미지 업로드 발급과 상태 조회 | `images` |

### 패키지 의존 규칙

`ArchitectureTest`가 빌드 때 검사한다. 어기면 빌드가 실패한다.

- controller는 repository를 직접 쓰지 않는다.
- `common`은 기능 도메인에 의존하지 않는다.
- `mediaprocessor`는 controller와 `config`에 의존하지 않는다.
- `mediaprocessor`는 JPA와 Spring Data를 쓰지 않는다. DB는 `JdbcTemplate`으로 다룬다.
- 최상위 패키지끼리 순환 의존이 없다.

## 공통 규칙

- 모든 응답에 `X-Request-Id`가 붙는다. 오류 본문의 `requestId`, 로그의 요청 ID와 같은 값이다. 로그 형식은 위 "로그 형식"을 본다.
- 오류 응답은 `{ code, message, requestId }` 형식이다. 기능 코드에서는 `ApiException`을 던진다.
- 가입, 로그인, OAuth 시작, 쿠키로 인증하는 상태 변경은 `AllowedOrigins.verify()`로 `Origin`을 허용 출처와 정확히 비교한다. 없거나 다르면 403 `FORBIDDEN`. CORS도 같은 허용 출처를 쓰고, 다른 출처의 요청은 같은 403으로 막는다. 근거: plasurf-docs `infrastructure/deployment.md` "쿠키와 요청 출처 검증"
- 인증 응답과 오류 응답에는 `Cache-Control: private, no-store`(`CacheHeaders`)를 붙인다. 공개 응답인 동의 문서 원문의 성공 응답만 `public, max-age=3600`이다.
- 브라우저에 주는 무작위 토큰은 `RandomToken`으로 만들고 DB에는 SHA-256만 저장한다. 예외: 이메일 링크 토큰(`LinkToken`)은 같은 `email_verifications.secret_digest`에 저장하는 코드처럼 `EmailCodeDigester`의 HMAC으로 저장한다.
- 현재 시각은 `Clock` 빈에서 얻는다.
- 로그에 남기면 안 되는 값은 [docs/code-guide.md](docs/code-guide.md) "로그"를 따른다.

## 비밀값

- 로컬 비밀값은 `config/application-local.yml`과 `.env`에만 둔다. 둘 다 git과 Docker 이미지에서 빠진다.
  - `config/application-local.yml`: `local` 프로필로 읽는 Spring 설정
  - `.env`: docker compose와 앱의 `DB_*` 환경 변수가 읽는 값(위 "실행"). 항목은 `.env.example`을 따르고, `.env.example`의 비밀번호 칸은 비워 둔다.
- `src/main/resources`의 yml에는 비밀값을 넣지 않는다. jar와 이미지에 그대로 들어간다.
- 운영 비밀값은 Secret Manager에 있다.

## CI

PR과 `dev` push마다 `.github/workflows/ci.yml`이 돈다. `main` push에서는 `.github/workflows/image.yml`이 `ci.yml`을 불러 같은 실행에서 돌린다. 세 검사는 `main`, `dev` 룰셋의 필수 검사라 통과해야 머지된다.

- 비밀값 검사: gitleaks로 전체 커밋 기록을 검사하고, 찾으면 실패한다.
- Co-Authored-By 검사: 커밋에 Claude 이름이나 Anthropic 주소가 든 `Co-Authored-By` 줄이 있으면 실패한다.
- 빌드와 테스트: plasurf-infra 서브모듈을 읽기 전용 배포 키(시크릿 `PLASURF_INFRA_DEPLOY_KEY`)로 받은 뒤 `./gradlew build`. 포크에서 온 PR은 시크릿이 없어 실패한다.

dev로 가는 PR은 코드래빗이 리뷰한다. 설정은 [.coderabbit.yaml](.coderabbit.yaml), 규칙은 [REVIEW.md](REVIEW.md), 읽는 법과 머지 기준은 [CONTRIBUTING.md](CONTRIBUTING.md) "PR 리뷰"에 있다.

### 이미지 올리기

`dev`에서는 검사만 한다. `main`에 push하면(`dev`를 합친 때) `.github/workflows/image.yml`이 필수 검사를 돌리고, 통과하면 그 커밋의 이미지를 `linux/amd64`로 빌드해 Artifact Registry에 `api:<전체 커밋 SHA>`로 올린다. 배포는 하지 않는다. 운영 배포는 `v*` 태그와 승인으로 따로 한다([docs/deployment.md](docs/deployment.md)).

- 같은 태그가 이미 있으면 다시 만들지 않는다. 워크플로를 다시 실행해도 같은 digest가 나온다.
- digest는 그 커밋의 상태 `이미지 digest`에 적는다.
- GCP에는 장기 키 없이 인증한다. plasurf-infra가 `main`에서 실행된 `image.yml`을 허용하므로, 파일 이름이나 기준 브랜치를 바꾸면 plasurf-infra의 허용 목록도 바꾼다.

아래 값을 저장소의 Actions 설정에 등록해야 돈다. `GCP_IMAGE_PUSH`가 `true`가 아니면 작업을 건너뛴다. 비밀값 세 개를 먼저 넣고 변수를 켠다.

| 이름 | 종류 | 값 |
|---|---|---|
| `GCP_WORKLOAD_IDENTITY_PROVIDER` | 비밀값 | Workload Identity 공급자의 전체 이름 |
| `GCP_IMAGE_PUSH_ACCOUNT` | 비밀값 | 이미지 올리기 전용 서비스 계정 |
| `GCP_IMAGE_REPOSITORY` | 비밀값 | Artifact Registry 저장소 주소 (이미지 이름 앞까지) |
| `GCP_IMAGE_PUSH` | 변수 | `true`면 올린다 |

값은 plasurf-infra를 적용한 사람이 `terraform output github_actions`로 확인한다.

## 문서

- 작업 지침: [CLAUDE.md](CLAUDE.md)
- 브랜치, 커밋, PR: [CONTRIBUTING.md](CONTRIBUTING.md)
- PR 리뷰 규칙: [REVIEW.md](REVIEW.md)
- 코드 작성 기준: [docs/code-guide.md](docs/code-guide.md)
- 테스트 작성 기준: [docs/test-guide.md](docs/test-guide.md)
- 운영 배포와 롤백: [docs/deployment.md](docs/deployment.md)
- API 계약과 정책: [plasurf-docs](plasurf-docs/README.md)

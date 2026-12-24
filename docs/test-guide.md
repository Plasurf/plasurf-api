# 테스트 작성 기준

## 1. 형식

- 테스트 클래스는 대상과 같은 패키지에 `{대상}Test`로 만든다.
- `@DisplayName`에 한국어로 무엇을 확인하는지 쓴다. 메서드 이름은 영어로 짧게 쓴다.
- 확인할 경우가 많을 때만 `@Nested`로 묶는다. 몇 개 안 되면 나누지 않는다.
- 본문은 준비, 실행, 확인 세 단락으로 나눈다.
- 경계값을 따로 테스트한다. 예: 시작 시각 정각, 한도와 같은 값
- 준비 코드가 여러 테스트에서 반복되면 테스트 클래스 안의 작은 메서드로 뺀다.

```java
@DisplayName("사용자명")
class UsernameTest {

    @Test
    @DisplayName("최대 길이와 같으면 만들 수 있다")
    void acceptsMaxLength() {
        String value = "a".repeat(MAX);

        Username username = Username.of(value);

        assertThat(username.value()).isEqualTo(value);
    }
}
```

## 2. 무엇을 테스트하나

- 공개된 메서드로 확인한다. private 메서드나 내부 필드를 직접 보지 않는다.
- 규칙은 도메인 객체 단위로 테스트한다. Spring 없이 `new`로 만들어 바로 확인한다. 서비스를 띄워야만 확인되는 규칙이 많다면 규칙이 서비스에 몰려 있다는 신호다.
- 인터페이스 구현이 여럿이면 각 구현이 같은 기대를 지키는지 각각 확인한다.
- 조회 메서드는 두 번 불러도 결과가 같은지 본다.
- API 문서의 상태 코드, 오류 코드, 처리 조건을 기대값으로 삼는다. 테스트 위에 근거 문서를 적는다.

## 3. 테스트 대역

- 협력 객체를 생성자로 받으므로, 테스트에서는 가짜 구현을 넣는다.
- 메일, 파일 저장소, 현재 시각(`Clock`)처럼 밖에 있는 것은 가짜로 바꾼다.
- 가짜는 직접 만든 간단한 구현을 먼저 쓴다. "메일을 보냈는가"처럼 호출 자체가 결과일 때만 Mockito로 호출을 확인한다.
- 로그는 `support`의 `LogCheck`로 확인한다. `CapturedOutput`의 `getAll`, `getOut`, `getErr`, `toString`을 직접 부르거나 `assertThat(output)`으로 단언하면 구조 테스트가 실패한다. 확인할 동작 전에 `LogCheck.fromNow(output)`을 만들고, 전체 로그를 볼 때는 `LogCheck.all(output)`을 쓴다. 없어야 할 값은 `lacks("이메일", email)`처럼 이름과 함께 넘긴다. 숫자 코드는 `lacksCode`, 대소문자를 가리지 않을 때는 `lacksIgnoringCase`를 쓴다.

## 4. 테스트 종류

| 종류 | 대상 | 방법 | 지금 있는 예 |
|---|---|---|---|
| 단위 | 도메인 객체, 서비스 | Spring 없이 `new`와 가짜 구현 | `SignupSessionTest`, `RandomTokenTest` |
| 웹 | 요청부터 응답까지 | `@SpringBootTest(RANDOM_PORT)`로 실제 서버를 띄워 HTTP로 확인 | `ErrorResponseTest`, `SignupSessionControllerTest` |
| 구조 | 패키지 의존 | ArchUnit | `ArchitectureTest` |
| 계약 | API 문서와 실제 응답 | 문서 예시대로 요청해 응답 확인 | 아직 없음 |
| DB | 저장소, 쿼리, DB 권한 | `@Import(PostgresTestDatabase.class)`. Testcontainers가 PostgreSQL 18을 띄우고 plasurf-infra 서브모듈의 `migrations/sql`을 Flyway로 적용한다. 앱은 회원 백엔드 계정(`plasurf_member`)으로 붙는다 | `DatabaseConnectionTest` |

- DB 테스트는 Docker가 필요하다. 컨테이너는 테스트 실행 한 번에 하나만 띄워 모든 테스트가 같이 쓴다. 테스트가 행을 만들면 그 테이블을 테스트 앞뒤로 비운다(`SignupSessionControllerTest`). 다른 테스트가 빈 테이블을 기대할 수 있다. 시각은 `@Primary` 고정 `Clock` 빈으로 바꾼다.
- 계약 테스트 대상은 plasurf-docs `design/api/README.md` "구현 전 확인"에 정해져 있다(가입 재개, 게시글 중복 방지 등).

## 5. 통과 기준

- PR 전에 `./gradlew build`가 통과해야 한다. CI도 같은 명령을 돌린다.
- 테스트 메서드 하나는 60초를 넘기면 실패한다(`src/test/resources/junit-platform.properties`). `@BeforeAll` 같은 준비 단계에는 걸리지 않는다. CI "빌드와 테스트" 작업은 20분에 끊는다.
- 버그를 고칠 때는 먼저 그 버그로 실패하는 테스트를 쓰고, 고친 뒤 통과하는 것을 확인한다.

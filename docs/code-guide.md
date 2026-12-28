# 코드 작성 기준

> 초안. 기준은 "나중에 바꾸기 쉬운가"다. 숫자로 적은 기준은 판단을 돕는 선일 뿐이고, 함께 바뀌는 코드인지가 더 중요하다.

## 1. 책임 나누기

- 판단과 계산은 그 데이터를 가진 도메인 객체에 둔다. 서비스는 조회, 위임, 저장 흐름을 맡는다.
- 서비스에 짧은 판단 하나 정도는 둬도 된다. 같은 판단이 두 곳 이상에서 쓰이면 도메인 객체의 메서드로 옮긴다.

```java
// 여러 곳에서 이렇게 묻고 직접 판단하고 있다면
if (post.getProfile().getVisibility() == PRIVATE && !followService.isFollowing(viewer, post.getProfile())) { ... }

// 판단을 가진 객체에 시킨다
if (!post.isVisibleTo(viewer)) { ... }
```

## 2. 상태 변경

- 엔티티에 `@Setter`, `@Data`를 쓰지 않는다. 상태 변경은 의도가 드러나는 메서드로 한다. 예: `profile.rename(newUsername)`
- getter는 써도 된다. 다만 꺼낸 값으로 밖에서 같은 판단을 반복하고 있다면 1절처럼 그 판단을 객체로 옮긴다.
- `a.getB().getC().doSomething()`처럼 남의 내부를 여러 단계 타고 들어가지 않는다. DTO, record처럼 값을 담는 것이 목적인 객체는 괜찮다.

## 3. 이름

- 방법보다 하는 일을 이름으로 짓는다. `sendByEmail()`, `saveToS3()`보다 `notify()`, `store()`
- 메서드 이름에 내부 구현이나 종류를 넣지 않는다. 종류가 바뀌면 부르는 쪽도 바뀐다.

## 4. 조회와 변경

- 값을 돌려주는 메서드(`find`, `is`, `has`, `calculate`)는 상태를 바꾸지 않는다. 같은 조회를 두 번 부르면 결과가 같아야 한다.
- 상태를 바꾸는 메서드는 되도록 값을 돌려주지 않는다. 꼭 돌려줘야 하면 이유를 주석에 적는다.

## 5. 분기와 인터페이스

과하게 나누지 않는다. 나누는 기준은 반복이다.

- 분기(`if`, `switch`)가 한 곳에만 있으면 그대로 둔다.
- 같은 종류로 나누는 분기가 여러 곳에서 반복되면(2~3곳 이상) 인터페이스와 구현 클래스로 나눈다. 새 종류가 생길 때 고칠 곳이 한 곳이 되게 하려는 것이다.
- 구현이 하나뿐이면 인터페이스를 미리 만들지 않는다. 예외는 테스트에서 바꿔 끼워야 하는 외부 연동(메일, 파일 저장소)이다.
- 재사용은 상속보다 필드로 갖는 쪽을 먼저 고려한다.

## 6. 의존성

- 협력 객체는 생성자로 받는다. 필드는 `final`, Lombok `@RequiredArgsConstructor`
- 클래스 안에서 협력 객체를 `new`로 만들지 않는다. 표준 클래스(`ArrayList` 등)와 값 객체는 괜찮다.
- 외부 연동은 `infra/` 아래에 두고, 쓰는 쪽은 인터페이스에 의존한다.
- 현재 시각은 `LocalDateTime.now()`를 곳곳에서 부르지 않고 `Clock`을 받는다. 테스트에서 시각을 고정할 수 있다.

### 필드로 둘까, 인자로 받을까

다른 도메인 객체를 언제 필드로 알아도 되는지의 기준이다.

- 한두 메서드에서만 쓰면 메서드 인자로 받는다.
- 같은 대상을 여러 메서드가 인자로 반복해서 받으면 필드로 둔다. 3번 이상이면 필드로 옮기고, 2번이라도 늘 함께 쓰이면 옮겨도 된다.
  - 서비스라면 생성자로 주입한다.
  - 도메인 객체라면 필드로 갖고, 메서드는 그 필드를 쓴다.

```java
// 같은 대상을 메서드마다 넘기고 있다면
void follow(Profile me, Profile target) { ... }
void block(Profile me, Profile target) { ... }
void mute(Profile me, Profile target) { ... }

// 한 번만 넘기고 필드로 쓴다
class Relationship {
    private final Profile me;
    private final Profile target;
    void follow() { ... }
    void block() { ... }
    void mute() { ... }
}
```

## 7. 패키지 의존

`ArchitectureTest`가 빌드 때 검사한다. 규칙은 [README](../README.md) "패키지 의존 규칙"

## 8. 오류 응답

- 기능 오류는 `ApiException`을 던진다. `code`와 상태는 plasurf-docs의 해당 API 문서에 정의된 값을 그대로 쓴다.
- 문서에 없는 코드를 새로 만들어야 하면 먼저 `결정 필요` 이슈를 연다.

## 9. 로그

근거: plasurf-docs `infrastructure/operations.md` "로그"

### 남기지 않는 것

- 인증 비밀: 비밀번호, 이메일 인증 코드, 재설정 링크의 토큰
- 토큰: Access JWT, 갱신 토큰, 쿠키 값
- OAuth 콜백의 쿼리 원문 (`code`, `state`)
- 이메일 주소
- 신고 증빙 원문

### 지키는 방법

- 요청 객체, DTO, 엔티티를 통째로 로그에 찍지 않는다. 필요한 ID만 골라 찍는다.

  ```java
  log.info("로그인 요청: {}", request);                 // X: 이메일과 비밀번호가 찍힌다
  log.info("로그인 실패: accountId={}", account.getId()); // O
  ```

- 위 값을 가진 클래스에 Lombok `@ToString`을 붙일 때는 해당 필드에 `@ToString.Exclude`를 단다. 예외가 객체를 문자열로 바꾸면서 로그에 남을 수 있다.
- 예외 메시지에도 위 값을 넣지 않는다. 예외 메시지는 오류 로그에 그대로 남는다.
- 로그에는 요청 ID가 자동으로 붙는다(`requestId`). 응답의 `X-Request-Id`와 같은 값이라 이 값으로 요청 하나의 로그를 모아 볼 수 있다.

### 형식

- 로그는 한 줄 JSON이다(`common/log/CloudLoggingFormatter`, 필드는 README "로그 형식"). 심각도는 로그 수준에서 정해진다.
- MDC에 값을 넣어도 로그에 나오지 않는다. 필드를 늘리려면 위 형식 클래스에 적는다. 위 "남기지 않는 것"은 필드에도 적용한다.
- 예외를 남길 때는 문장에 붙이지 말고 마지막 인자로 넘긴다. 그래야 `stack_trace`에 실린다. 외부 요청의 예외처럼 메시지에 주소나 값이 들어 있을 수 있으면 넘기지 않고 예외 종류만 적는다.

  ```java
  log.error("저장 실패: " + e);                     // X: 스택이 남지 않는다
  log.error("저장 실패: accountId={}", accountId, e); // O
  ```

## 10. 지표

근거: plasurf-docs `infrastructure/operations.md` "앱에서 보내는 지표"

- 보낼 지표는 `application.yml`의 `management.metrics.enable`에 이름을 적어야 나간다. 적지 않은 것은 만들어지지 않는다. 설정과 전송 방식은 [README](../README.md) "지표".
- 라벨은 정해진 값(enum 등)만 쓴다. 이메일, IP, ID, 예외 메시지를 넣지 않는다.
- 업무 지표의 이름과 라벨 이름은 `infra/metrics/MetricNames`에 적는다. 세는 메서드(`MemberMetrics`, 처리기는 `mediaprocessor/ConversionFailureMetrics`)는 enum만 받고, 라벨 조합을 생성자에서 모두 등록한다.
- DB에 쓴 결과를 세는 지표는 커밋된 뒤에 센다.
- 전송기(`infra/metrics`)는 예외를 던지지 않는다. 던지면 전송 라이브러리가 스택과 메시지를 로그에 남긴다.

## 11. 주석

- 무엇을 하는지보다 왜 그렇게 했는지를 적는다.
- 일부러 다른 방법을 버렸다면 무엇을 버렸고 왜인지 적는다.
- 규칙의 근거가 plasurf-docs에 있으면 문서 경로와 절을 적는다.

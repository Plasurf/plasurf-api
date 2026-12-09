# api, worker, media-processor가 이 이미지 하나를 같이 쓴다.
# 무엇으로 뜰지는 실행할 때 프로필로 정한다. 예: --spring.profiles.active=worker
# 근거: plasurf-docs infrastructure/operations.md "주기 작업 (worker)" (이미지 하나로 빌드)

# 기본 이미지는 버전과 digest로 고정한다. 같은 태그라도 내용이 바뀔 수 있어서다.
# 올릴 때: docker buildx imagetools inspect eclipse-temurin:<태그> 로 digest를 확인해 같이 바꾼다.
FROM eclipse-temurin:25.0.5.1_2-jdk@sha256:52caa0722fa695e3a66e032aaae9d3aac46662fdb8b63dfa81456050226eed75 AS build
WORKDIR /workspace
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
RUN ./gradlew --no-daemon dependencies > /dev/null
COPY src src
RUN ./gradlew --no-daemon bootJar

FROM eclipse-temurin:25.0.5.1_2-jre@sha256:dfc3c9a1ed9f76349636383b3d207457dbf79738a392d6318a02a4f893931658
WORKDIR /app
RUN useradd --system --uid 10001 app
COPY --from=build /workspace/build/libs/*-SNAPSHOT.jar app.jar
USER app
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

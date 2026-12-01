# ---- build ----
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
# 이미지 빌드 중에는 spotlessApply(자동 정렬)를 돌리지 않는다. 정렬은 로컬에서 끝난 코드만 들어온다는 전제
ENV CI=true

COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
RUN chmod +x gradlew && ./gradlew dependencies --no-daemon > /dev/null

COPY src src
RUN ./gradlew bootJar --no-daemon

# ---- runtime ----
FROM eclipse-temurin:21-jre
# 베이스 이미지에 남아 있는 OS 패키지 보안 업데이트를 적용한다 (perl, ca-certificates 등 ECR 스캔 지적 항목)
# 같은 RUN 안에서 apt 캐시를 지워 이미지가 커지지 않게 한다
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get upgrade -y \
    && apt-get clean \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /app/build/libs/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]

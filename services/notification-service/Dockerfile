FROM eclipse-temurin:21-jdk-jammy@sha256:4b1a74fbffbe6b4e7b6f0171a472478282fb463790a51edf10e465d578f22b69 AS build
WORKDIR /workspace
COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
COPY infrastructure/config-server/build.gradle ./infrastructure/config-server/build.gradle
COPY infrastructure/eureka-server/build.gradle ./infrastructure/eureka-server/build.gradle
COPY infrastructure/api-gateway/build.gradle ./infrastructure/api-gateway/build.gradle
COPY infrastructure/pg-mock/build.gradle ./infrastructure/pg-mock/build.gradle
COPY services/group-purchase-service/build.gradle ./services/group-purchase-service/build.gradle
COPY services/member-service/build.gradle ./services/member-service/build.gradle
COPY services/payment-service/build.gradle ./services/payment-service/build.gradle
COPY services/notification-service/build.gradle ./services/notification-service/build.gradle
RUN --mount=type=cache,target=/root/.gradle,sharing=locked bash ./gradlew :notification-service:dependencies --configuration runtimeClasspath --no-daemon
COPY services/notification-service/src/main ./services/notification-service/src/main
RUN --mount=type=cache,target=/root/.gradle,sharing=locked bash ./gradlew :notification-service:bootJar --no-daemon

FROM eclipse-temurin:21-jre-jammy@sha256:1eac8b8fee11ca7d6725a48bc5d41992ed1561504ebae25490d2d062847e8269
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system app && useradd --system --gid app app
WORKDIR /app
COPY --from=build --chown=app:app /workspace/services/notification-service/build/libs/notification-service-0.0.1-SNAPSHOT.jar app.jar
USER app
EXPOSE 8084
ENTRYPOINT ["java", "-jar", "app.jar"]

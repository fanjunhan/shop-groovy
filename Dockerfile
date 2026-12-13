# syntax=docker/dockerfile:1.7
FROM gradle:8.14-jdk25 AS build
WORKDIR /src
COPY --chmod=755 gradlew gradlew
COPY gradle gradle
COPY settings.gradle build.gradle ./
COPY src src
# 依赖层单独缓存
RUN --mount=type=cache,target=/home/gradle/.gradle \
    gradle --no-daemon dependencies >/dev/null || true
RUN --mount=type=cache,target=/home/gradle/.gradle \
    gradle --no-daemon clean build -x test && \
    cp build/libs/shop-groovy-*-all.jar /app.jar

FROM eclipse-temurin:25-jre-alpine
RUN addgroup -S shop && adduser -S shop -G shop
WORKDIR /app
COPY --from=build /app.jar app.jar
USER shop
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=3s --start-period=20s --retries=3 \
  CMD wget -qO- http://localhost:8080/health || exit 1
# 容器内存受限时显式设 MaxRAMPercentage；G1 为 JDK25 默认
ENTRYPOINT ["sh","-c","exec java -XX:MaxRAMPercentage=75 -XX:+UseG1GC \
  -Djava.security.egd=file:/dev/./urandom \
  -Dmicronaut.environments=prod \
  -jar /app/app.jar"]

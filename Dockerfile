# syntax=docker/dockerfile:1

# ---- Build stage: compile and package the Spring Boot jar ----
FROM eclipse-temurin:21-jdk AS build
WORKDIR /workspace

COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
COPY src/ src/

# Tests are not run here: the integration tests need Docker (Testcontainers), and CI runs `./mvnw verify` as its own
# job. The cache mount keeps downloaded Maven dependencies between builds without baking them into an image layer.
RUN --mount=type=cache,target=/root/.m2 \
    ./mvnw -B -ntp -q package -DskipTests \
 && cp target/order-platform-*.jar app.jar

# ---- Runtime stage: JRE only, no build tools or sources ----
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

# Run as an unprivileged user, not root.
RUN addgroup -S app && adduser -S app -G app
USER app

COPY --from=build /workspace/app.jar app.jar

EXPOSE 8080

# Exec form, so `java` is PID 1 and receives SIGTERM directly: that triggers Spring's graceful shutdown
# (server.shutdown=graceful) instead of the process being killed mid-request.
# MaxRAMPercentage: the JVM sizes its heap from the container memory limit; the default (25%) wastes most of it.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]

# syntax=docker/dockerfile:1
# Multi-stage build for Render (Free web service, 512 MB RAM).
# No Gradle wrapper is committed, so the builder stage uses the official Gradle image.

# ---------- Stage 1: build the fat jar ----------
FROM gradle:8.12-jdk21-alpine AS builder
WORKDIR /home/gradle/project

# Dependency layer (cached until the build files change)
COPY --chown=gradle:gradle build.gradle.kts settings.gradle.kts ./
RUN gradle --no-daemon dependencies --configuration runtimeClasspath > /dev/null 2>&1 || true

COPY --chown=gradle:gradle src ./src
COPY --chown=gradle:gradle data ./data

# Tests run locally / in CI (gradle clean build); the image build only packages the jar.
RUN gradle bootJar --no-daemon -x test \
    && cp build/libs/*.jar /home/gradle/project/app.jar

# ---------- Stage 2: runtime ----------
FROM eclipse-temurin:21-jre-alpine AS runtime

# su-exec lets the entrypoint start as root (to fix secret-file permissions) and then drop to appuser.
RUN apk add --no-cache su-exec \
    && addgroup -S app \
    && adduser -S -G app -h /app -s /sbin/nologin appuser

WORKDIR /app

COPY --from=builder /home/gradle/project/app.jar /app/app.jar
# Runtime data: data/sample-pacs008.xml (ISO 20022 demo) and data/paysim-sample.csv (replay, off in prod)
COPY --from=builder /home/gradle/project/data /app/data
COPY docker-entrypoint.sh /app/docker-entrypoint.sh
RUN chmod +x /app/docker-entrypoint.sh && chown -R appuser:app /app

ENV SPRING_PROFILES_ACTIVE=prod \
    PORT=8080 \
    JAVA_OPTS="-Xmx256m -XX:MaxMetaspaceSize=128m -Xss256k -XX:+UseSerialGC -XX:ReservedCodeCacheSize=64m -XX:TieredStopAtLevel=1 -Djava.security.egd=file:/dev/./urandom"

EXPOSE 8080

# Starts as root, prepares Kafka certificate files, then runs the JVM as appuser.
ENTRYPOINT ["/app/docker-entrypoint.sh"]

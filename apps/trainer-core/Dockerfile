# Base images are pinned by digest; the tag is kept for readability and
# Dependabot (docker ecosystem) refreshes both.
FROM maven:3.10.0-eclipse-temurin-27@sha256:a83dca2f65c72ace081f55a63231adbd6d88741caa4fdc68f7d5c9e450d1070c AS build
WORKDIR /workspace
COPY pom.xml ./
COPY apps/trainer-core/pom.xml apps/trainer-core/pom.xml
COPY apps/trainer-mcp/pom.xml apps/trainer-mcp/pom.xml
COPY apps/trainer-core/src apps/trainer-core/src
RUN mvn -pl apps/trainer-core -am -DskipTests package

FROM eclipse-temurin:25-jre-jammy@sha256:1c6798886da1ae157e6c751cedb80eacf15d883e651ffe9acdcc534c19f482de
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/* \
    && groupadd --system --gid 10001 mindtrain \
    && useradd --system --uid 10001 --gid 10001 --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin mindtrain
WORKDIR /app
COPY --from=build /workspace/apps/trainer-core/target/trainer-core-*.jar app.jar
# The application does not write to disk; Spring Boot only needs the
# world-writable /tmp that the base image already provides.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
USER 10001:10001
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=30s --retries=20 \
  CMD curl -fsS http://127.0.0.1:8080/actuator/health || exit 1
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

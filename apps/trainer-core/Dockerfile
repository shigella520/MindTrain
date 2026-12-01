# Base images are pinned by digest; the tag is kept for readability and
# Dependabot (docker ecosystem) refreshes both.
FROM maven:3.9.9-eclipse-temurin-21@sha256:3a4ab3276a087bf276f79cae96b1af04f53731bec53fb2e651aca79e4b10211e AS build
WORKDIR /workspace
COPY pom.xml ./
COPY apps/trainer-core/pom.xml apps/trainer-core/pom.xml
COPY apps/trainer-mcp/pom.xml apps/trainer-mcp/pom.xml
COPY apps/trainer-core/src apps/trainer-core/src
RUN mvn -pl apps/trainer-core -am -DskipTests package

FROM eclipse-temurin:21-jre-jammy@sha256:a1f290685211bdddc1bae17d9de360807e6e2c21db84111d9420416786905e9c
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

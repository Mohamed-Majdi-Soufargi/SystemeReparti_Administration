# Build context = repo root (see deploy/docker-compose.yml)
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY pom.xml .
COPY common common
COPY coordinator coordinator
COPY worker worker
RUN --mount=type=cache,target=/root/.m2 mvn -q -B -pl worker -am package -DskipTests

FROM eclipse-temurin:17-jre
RUN useradd --system --create-home agent \
 && mkdir -p /var/lib/marketplace/tasks \
 && chown agent /var/lib/marketplace/tasks
WORKDIR /app
COPY --from=build /src/worker/target/worker-*.jar worker.jar
COPY --from=build /src/worker/target/lib lib
COPY --chmod=0755 scripts/healthcheck.sh /app/healthcheck.sh
USER agent
ENV TASK_DIR=/var/lib/marketplace/tasks
HEALTHCHECK --interval=30s --timeout=8s --start-period=40s --retries=3 CMD ["/app/healthcheck.sh"]
# Small fixed heap so the agent's own footprint stays predictable inside the container limit.
ENTRYPOINT ["java", "-Xmx128m", "-XX:+UseSerialGC", "-jar", "/app/worker.jar"]

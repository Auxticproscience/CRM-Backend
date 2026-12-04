# syntax=docker/dockerfile:1
FROM gradle:9.9.3-jdk25 AS build
WORKDIR /build
COPY build.gradle.kts settings.gradle.kts ./
COPY src/main ./src/main
RUN gradle --no-daemon --console=plain bootJar

FROM eclipse-temurin:25-jre-noble AS runtime
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 crm \
    && useradd --uid 10001 --gid crm --no-create-home --shell /usr/sbin/nologin crm
WORKDIR /app
COPY --from=build --chown=crm:crm /build/build/libs/crm-backend.jar ./app.jar
USER 10001:10001
ENV PORT=8080
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=90s --retries=3 \
    CMD curl --fail --silent --max-time 4 "http://127.0.0.1:${PORT}/actuator/health/readiness" > /dev/null || exit 1
STOPSIGNAL SIGTERM
ENTRYPOINT ["java","-XX:MaxRAMPercentage=70.0","-Djava.io.tmpdir=/tmp","-jar","/app/app.jar"]

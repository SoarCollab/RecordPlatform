# Build context: repository root (platform-api is a cross-module dependency)
# Usage: docker build -f platform-fisco/Dockerfile -t recordplatform-fisco .
#
# TLS certs (ca.crt, sdk.crt, sdk.key, etc.) are NOT bundled into the image.
# Mount them at runtime: -v /host/certs:/app/conf:ro

# ── Stage 1: Build ──────────────────────────────────────────────────────────
FROM maven:3.9-eclipse-temurin-25 AS build

WORKDIR /workspace

# Install shared BOM
COPY platform-bom/ platform-bom/
RUN mvn -f platform-bom/pom.xml install -N -q

# Install shared interfaces
COPY platform-api/ platform-api/
RUN mvn -f platform-api/pom.xml clean install -DskipTests -q

# Build FISCO blockchain service
COPY platform-fisco/ platform-fisco/
RUN mvn -f platform-fisco/pom.xml clean package -DskipTests -q

# ── Stage 2: Runtime ────────────────────────────────────────────────────────
FROM eclipse-temurin:25-jre-noble AS runtime

# FISCO Java SDK unpacks native JNI libs to ${user.home}/.fisco on startup.
# -d /app ensures user home is /app so the SDK can write there.
RUN groupadd -g 10001 -r app && useradd -u 10001 -r -g app -d /app -m -s /sbin/nologin app
WORKDIR /app

# Download and verify the agent bytes used by the exporter contract test.
ADD https://github.com/open-telemetry/opentelemetry-java-instrumentation/releases/download/v2.28.0/opentelemetry-javaagent.jar /opt/otel/opentelemetry-javaagent.jar
RUN printf '%s  %s\n' \
    '130606aed07f101458fe42b8f453ef3a2536f6bce8a7ae64f222f5688ada2500' \
    '/opt/otel/opentelemetry-javaagent.jar' | sha256sum -c - \
    && chmod 644 /opt/otel/opentelemetry-javaagent.jar

COPY --from=build /workspace/platform-fisco/target/platform-fisco-0.0.2-SNAPSHOT.jar app.jar

# Prepare writable runtime directories before switching to the non-root user.
RUN mkdir -p /app/conf /var/lib/record-platform/besu-nonce \
    && chown -R 10001:10001 /app /var/lib/record-platform
USER 10001:10001

EXPOSE 8091

ENV SPRING_PROFILES_ACTIVE=prod

# OTel Java Agent configuration
ENV OTEL_SERVICE_NAME=record-platform-fisco
ENV OTEL_TRACES_EXPORTER=otlp
ENV OTEL_METRICS_EXPORTER=otlp
ENV OTEL_INSTRUMENTATION_MICROMETER_ENABLED=true
ENV OTEL_LOGS_EXPORTER=none
ENV OTEL_EXPORTER_OTLP_PROTOCOL=grpc
ENV OTEL_EXPORTER_OTLP_ENDPOINT=http://otel-collector:4317
ENV OTEL_TRACES_SAMPLER=parentbased_traceidratio
ENV OTEL_TRACES_SAMPLER_ARG=0.1
ENV OTEL_JAVAAGENT_ENABLED=true
# Project Leyden AOT Cache (JEP 483/514): pre-train via scripts/build-aot-cache.sh and mount /app/app.aot at runtime
ENV AOT_CACHE_ENABLED=true
ENV AOT_CACHE_PATH=/app/app.aot

ENTRYPOINT ["sh", "-c", "if [ \"${OTEL_JAVAAGENT_ENABLED:-true}\" = \"true\" ]; then \
    OTEL_AGENT_OPT='-javaagent:/opt/otel/opentelemetry-javaagent.jar'; \
  else \
    OTEL_AGENT_OPT=''; \
  fi; \
  if [ \"${AOT_CACHE_ENABLED:-true}\" = \"true\" ] && [ -f \"${AOT_CACHE_PATH:-/app/app.aot}\" ]; then \
    AOT_OPT=\"-XX:AOTCache=${AOT_CACHE_PATH:-/app/app.aot}\"; \
  else \
    AOT_OPT=''; \
  fi; \
  exec java -Xms512m -Xmx1024m -XX:+UseG1GC ${AOT_OPT} ${OTEL_AGENT_OPT} -jar app.jar"]

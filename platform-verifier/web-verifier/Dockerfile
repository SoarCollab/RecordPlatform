# Build context: repository root
# Usage: docker build -f platform-verifier/web-verifier/Dockerfile -t recordplatform-verifier-web .

FROM maven:3.9-eclipse-temurin-25 AS build

WORKDIR /workspace
# Install shared BOM
COPY platform-bom/ platform-bom/
RUN mvn -f platform-bom/pom.xml install -N -q

COPY platform-verifier/ platform-verifier/
RUN mvn -f platform-verifier/pom.xml -pl web-verifier -am clean package -DskipTests -q

FROM eclipse-temurin:25-jre-noble AS runtime

RUN groupadd -g 10001 -r verifier \
    && useradd -u 10001 -r -g verifier -d /app -m -s /sbin/nologin verifier \
    && mkdir -p /tmp/record-platform-verifier \
    && chown 10001:10001 /tmp/record-platform-verifier

WORKDIR /app
COPY --from=build /workspace/platform-verifier/web-verifier/target/platform-verifier-web.jar app.jar

# Pre-train Project Leyden AOT cache (JEP 514) during image build with timeout and graceful fallback
RUN timeout 180 java -Djava.io.tmpdir=/tmp/record-platform-verifier \
    -Dspring.context.exit=onRefresh \
    -XX:AOTCacheOutput=/app/app.aot \
    -jar /app/app.jar \
    && chown 10001:10001 /app/app.aot \
    || { echo "AOT cache training skipped; starting without -XX:AOTCache"; rm -f /app/app.aot; }; \
    rm -rf /tmp/record-platform-verifier/*

USER 10001:10001
EXPOSE 8093

ENV AOT_CACHE_ENABLED=true
ENV AOT_CACHE_PATH=/app/app.aot

ENTRYPOINT ["sh", "-c", "if [ \"${AOT_CACHE_ENABLED:-true}\" = \"true\" ] && [ -f \"${AOT_CACHE_PATH:-/app/app.aot}\" ]; then \
    AOT_OPT=\"-XX:AOTCache=${AOT_CACHE_PATH:-/app/app.aot}\"; \
  else \
    AOT_OPT=''; \
  fi; \
  exec java -Djava.io.tmpdir=/tmp/record-platform-verifier -XX:+UseG1GC ${AOT_OPT} -jar app.jar \"$@\"", "sh"]

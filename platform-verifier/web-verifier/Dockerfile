# Build context: repository root
# Usage: docker build -f platform-verifier/web-verifier/Dockerfile -t recordplatform-verifier-web .

FROM maven:3.9-eclipse-temurin-21 AS build

WORKDIR /workspace
# Install shared BOM
COPY platform-bom/ platform-bom/
RUN mvn -f platform-bom/pom.xml install -N -q

COPY platform-verifier/ platform-verifier/
RUN mvn -f platform-verifier/pom.xml -pl web-verifier -am clean package -DskipTests -q

FROM eclipse-temurin:21-jre-noble AS runtime

RUN groupadd -g 10001 -r verifier \
    && useradd -u 10001 -r -g verifier -d /app -m -s /sbin/nologin verifier \
    && mkdir -p /tmp/record-platform-verifier \
    && chown 10001:10001 /tmp/record-platform-verifier

WORKDIR /app
COPY --from=build /workspace/platform-verifier/web-verifier/target/platform-verifier-web.jar app.jar

USER 10001:10001
EXPOSE 8093

ENTRYPOINT ["java", "-Djava.io.tmpdir=/tmp/record-platform-verifier", "-XX:+UseG1GC", "-jar", "app.jar"]

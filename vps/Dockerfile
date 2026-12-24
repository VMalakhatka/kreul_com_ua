# Build with vps/context.sh from the reviewed local Git commit.
FROM maven:3.9.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY pom.xml .
COPY src/ src/
ENV LOG_DIR=/tmp/kreul-test-logs
RUN mvn -B -ntp verify && test -s target/Proect_Lavka-0.0.1-SNAPSHOT.jar

FROM eclipse-temurin:17-jdk-jammy
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends wget && rm -rf /var/lib/apt/lists/*
COPY --from=build /src/target/Proect_Lavka-0.0.1-SNAPSHOT.jar /app/app.jar
COPY GIT_REVISION /app/GIT_REVISION
ARG REVISION
RUN test "$(cat /app/GIT_REVISION)" = "$REVISION"
LABEL org.opencontainers.image.revision=$REVISION
USER 10001:10001
ENV SERVER_PORT=8080 LOG_DIR=/tmp/logs
ENV JAVA_TOOL_OPTIONS="-XX:+UseG1GC -Xms128m -Xmx768m -XX:+ExitOnOutOfMemoryError"
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s --retries=3 CMD wget -qO- http://127.0.0.1:8080/healthz >/dev/null || exit 1
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

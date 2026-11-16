# syntax=docker/dockerfile:1.7

FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /workspace

COPY agent_zfr/pom.xml agent_zfr/pom.xml
RUN --mount=type=cache,target=/root/.m2 cd agent_zfr && mvn -B -DskipTests dependency:go-offline

COPY agent_zfr/src agent_zfr/src
RUN --mount=type=cache,target=/root/.m2 cd agent_zfr && mvn -B -DskipTests package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app

RUN apk add --no-cache tzdata \
  && addgroup -S labelhub \
  && adduser -S -G labelhub labelhub \
  && mkdir -p /app/agent_zfr/prompts /app/agent_zfr/skills \
  && chown -R labelhub:labelhub /app

COPY --from=build --chown=labelhub:labelhub /workspace/agent_zfr/target/labelhub-agent-zfr-*.jar /app/app.jar
COPY --chown=labelhub:labelhub agent_zfr/prompts /app/agent_zfr/prompts
COPY --chown=labelhub:labelhub agent_zfr/skills /app/agent_zfr/skills

ENV LABELHUB_ZFR_PROMPTS_DIR=/app/agent_zfr/prompts \
    LABELHUB_ZFR_SKILLS_DIR=/app/agent_zfr/skills \
    TZ=Asia/Shanghai \
    JAVA_TOOL_OPTIONS=-Duser.timezone=Asia/Shanghai

EXPOSE 8092
USER labelhub

ENTRYPOINT ["sh", "-c", "java ${JAVA_OPTS:-} -jar /app/app.jar"]

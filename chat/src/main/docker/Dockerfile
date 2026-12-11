####
# Multi-stage Dockerfile for smile-chat (stateful web/mobile AI chat app, auth,
# conversations, multimedia blobs, Kirin agent bridge, and /v1/* inference proxy).
#
# Build from the repository root:
#   docker build -f chat/src/main/docker/Dockerfile -t ghcr.io/haifengl/smile-chat .
#
# Local AI (embedded H2):
#   docker run -p 8080:8080 -e QUARKUS_PROFILE=local -e SMILE_CHAT_UPSTREAM_URL=http://serve:8080 \
#     -v ./data:/data ghcr.io/haifengl/smile-chat
#
# Production / Cluster Portal (PostgreSQL):
#   docker run -p 8080:8080 -e QUARKUS_PROFILE=prod -e SMILE_DB_HOST=... -e SMILE_DB_PASSWORD=... \
#     ghcr.io/haifengl/smile-chat
####
FROM registry.access.redhat.com/ubi9/openjdk-25:latest AS build

USER root
RUN dnf install -y --setopt=install_weak_deps=False nodejs npm && dnf clean all

WORKDIR /work
COPY gradle gradle
COPY gradlew settings.gradle.kts gradle.properties ./
COPY buildSrc buildSrc
COPY base base
COPY deep deep
COPY webui webui
COPY chat chat

RUN ./gradlew :chat:build -PchatOnly -x test --no-daemon

FROM registry.access.redhat.com/ubi9/openjdk-25-runtime:latest

USER root
RUN mkdir -p /data /smile/users && chown -R 185:root /data /smile && chmod -R g+rwX /data /smile

ENV LANGUAGE='en_US:en' \
    QUARKUS_PROFILE='local' \
    SMILE_CHAT_DATA_DIR='/data' \
    SMILE_USERS_DIR='/smile/users'

COPY --chown=185 --from=build /work/chat/build/quarkus-app/lib/ /deployments/lib/
COPY --chown=185 --from=build /work/chat/build/quarkus-app/*.jar /deployments/
COPY --chown=185 --from=build /work/chat/build/quarkus-app/app/ /deployments/app/
COPY --chown=185 --from=build /work/chat/build/quarkus-app/quarkus/ /deployments/quarkus/

EXPOSE 8080
USER 185
ENV JAVA_OPTS_APPEND="-Dquarkus.http.host=0.0.0.0 -Djava.util.logging.manager=org.jboss.logmanager.LogManager"
ENV JAVA_APP_JAR="/deployments/quarkus-run.jar"

ENTRYPOINT [ "/opt/jboss/container/java/run/run-java.sh" ]

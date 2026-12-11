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
FROM registry.access.redhat.com/ubi10/openjdk-25:1.24 AS build

ARG NODE_VERSION=24.11.0
ARG GRADLE_ARGS=""
ARG TARGETARCH

USER root
RUN ARCH="${TARGETARCH:-amd64}"; case "$ARCH" in \
      amd64) echo x64 > /tmp/node_arch ;; \
      arm64) echo arm64 > /tmp/node_arch ;; \
      *) echo "unsupported TARGETARCH=${ARCH}" >&2; exit 1 ;; \
    esac
RUN microdnf install -y gzip tar xz && microdnf clean all
RUN curl -fsSL --retry 5 --retry-delay 10 "https://nodejs.org/dist/v${NODE_VERSION}/node-v${NODE_VERSION}-linux-$(cat /tmp/node_arch).tar.xz" \
    | tar -xJ -C /usr/local --strip-components=1

WORKDIR /work
COPY gradle gradle
COPY gradlew settings.gradle.kts gradle.properties ./
COPY buildSrc buildSrc
COPY base base
COPY deep deep
COPY webui webui
COPY chat chat

RUN (cd webui && npm ci)
RUN ./gradlew :chat:build -PchatOnly -x test --no-daemon ${GRADLE_ARGS}

FROM registry.access.redhat.com/ubi10/openjdk-25-runtime:1.24

LABEL org.opencontainers.image.title="SMILE Chat" \
      org.opencontainers.image.licenses="AGPL-3.0-or-later OR LicenseRef-SMILE-Commercial" \
      org.opencontainers.image.source="https://github.com/haifengl/smile" \
      org.opencontainers.image.url="https://www.aihalo.dev/licensing.html"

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

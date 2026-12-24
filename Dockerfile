ARG JAVA_BASE_IMAGE=registry.cn-qingdao.aliyuncs.com/dataease/alpine-openjdk21-jre

FROM --platform=$BUILDPLATFORM ${JAVA_BASE_IMAGE} AS agent-build
ARG TARGETARCH
RUN apk add --no-cache go
COPY docker/*.go src/main/resources/operations/vendor-dectl.sh /build/
RUN digest=$(sha256sum /build/vendor-dectl.sh | cut -d' ' -f1) && \
    CGO_ENABLED=0 GOOS=linux GOARCH=$TARGETARCH go build -trimpath -ldflags="-s -w -X main.dectlHash=$digest" -o /de-host-agent /build/*.go

FROM --platform=$BUILDPLATFORM node:22-bookworm-slim AS frontend-build
WORKDIR /build/frontend

COPY frontend/package.json frontend/package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --ignore-scripts --no-audit --no-fund
COPY frontend/ ./
COPY docs/ /build/docs/
RUN npm run build

FROM --platform=$BUILDPLATFORM ${JAVA_BASE_IMAGE} AS application-build
ARG MAVEN_MIRROR_URL=https://maven.aliyun.com/repository/central
WORKDIR /build

RUN apk add --no-cache openjdk21-jdk maven
COPY pom.xml ./
COPY docker/maven-settings.xml /tmp/maven-settings.xml
COPY src/ src/
COPY --from=frontend-build /build/target/generated-resources/operations/static/ target/generated-resources/operations/static/
RUN --mount=type=cache,target=/root/.m2/repository,sharing=locked \
    mvn -s /tmp/maven-settings.xml -B -ntp -Dfrontend.skip=true -Dassembly.skipAssembly=true package

FROM ${JAVA_BASE_IMAGE}
ARG APP_VERSION=1.1
LABEL org.opencontainers.image.version="v${APP_VERSION}" io.dataease.migration="true"
STOPSIGNAL SIGTERM

WORKDIR /opt/apps

RUN apk add --no-cache bash tar sed docker-cli docker-cli-compose curl iproute2 coreutils findutils util-linux procps acl && \
    addgroup -g 61537 migration && adduser -D -u 61537 -G migration -s /sbin/nologin migration && \
    install -d -o root -g root -m 0700 /run/de-private && \
    install -d -o migration -g migration -m 0700 /home/migration/sqlite && \
    install -d -o root -g migration -m 0750 /run/dataease-host
COPY --from=agent-build /de-host-agent /usr/local/sbin/de-host-agent
COPY --chmod=0755 src/main/resources/operations/migration-dectl.sh /usr/local/sbin/de-migration-dectl
COPY --chmod=0700 docker/local-files /usr/local/sbin/de-local-files
COPY --chmod=0700 src/main/resources/operations/uninstall-archive.sh /usr/local/sbin/de-uninstall-archive
COPY --chmod=0755 docker/setup-code /usr/local/bin/setup-code

COPY --from=application-build /build/target/dataease-migration-${APP_VERSION}.jar /opt/apps/app.jar
# Normalize only the packaged plugins, even for a checkout made with umask 077.
COPY --chown=0:61537 plugins/ /opt/apps/plugins/
RUN chmod 0750 /opt/apps/plugins && chmod 0640 /opt/apps/plugins/*.jar && \
    /bin/setpriv --reuid=61537 --regid=61537 --clear-groups \
    /bin/sh -ec 'for jar in /opt/apps/plugins/*.jar; do test -f "$jar" && test -r "$jar" || exit 1; done'

# SQLite JDBC extracts its native library at startup. Docker tmpfs mounts may be noexec.
ENV JAVA_OPTIONS="-Dorg.sqlite.tmpdir=/home/migration/sqlite"
ENV JAVA_APP_JAR=/opt/apps/app.jar
ENV JAVA_APP_DIR=/opt/apps
ENV MIGRATION_PLUGINS_DIRECTORY=/opt/apps/plugins
ENV MIGRATION_COPY_SYNC_TASK_LOGS=false
ENV OPERATIONS_DATA_DIRECTORY=/opt/apps/data/operations

VOLUME ["/opt/apps/data/operations"]

HEALTHCHECK --interval=15s --timeout=6s --retries=4 --start-period=45s CMD ["/usr/local/sbin/de-host-agent", "check"]

CMD ["/usr/local/sbin/de-host-agent", "run"]

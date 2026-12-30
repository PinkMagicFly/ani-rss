FROM maven:3.9-eclipse-temurin-25-libatomic@sha256:5fbca2c16d258f9ee3809b9c46d7a6d4fd64b300ce169bf9ce9c485fc4ff3439 AS verifier
COPY docker/VerifyRuntime.java /tmp/VerifyRuntime.java
RUN javac --release 17 -d /verify /tmp/VerifyRuntime.java

FROM eclipse-temurin:25-jre-noble@sha256:e1f573688f5faf6da5726c0edc3a52bfd8b160f512532ba3aa5a37a79d5c9ffb
ENTRYPOINT []

COPY --chmod=755 docker/run.sh /run.sh
COPY --chmod=755 docker/exec.sh /exec.sh
WORKDIR /usr/app
COPY ani-rss-application/target/ani-rss.jar ani-rss.jar
ARG VERSION
ARG REVISION
ARG CREATED
ARG JAR_SHA256
RUN --mount=type=bind,from=verifier,source=/verify,target=/verify \
    test -n "$VERSION" && test -n "$REVISION" && test -n "$CREATED" && \
    echo "$JAR_SHA256  ani-rss.jar" | sha256sum -c - && \
    command -v setpriv && java -cp /verify VerifyRuntime "$VERSION" "$REVISION" "$CREATED"
LABEL org.opencontainers.image.source="https://github.com/PinkMagicFly/ani-rss" \
      org.opencontainers.image.version=$VERSION \
      org.opencontainers.image.revision=$REVISION \
      org.opencontainers.image.created=$CREATED \
      ani.rss.jar.sha256=$JAR_SHA256
VOLUME /config
ENV PUID=0 PGID=0 UMASK=022
ENV SERVER_PORT=7789 CONFIG=/config TZ=Asia/Shanghai SWAGGER_ENABLED=false
EXPOSE $SERVER_PORT
CMD ["/exec.sh"]

FROM wushuo894/eclipse-temurin:25-jre-alpine@sha256:c6b0bfe7618cb4472abfdedb12fe3d559d289bbb68d8c8427bdf1557f52d5b7d

COPY --chmod=755 docker/run.sh /run.sh
COPY --chmod=755 docker/exec.sh /exec.sh
WORKDIR /usr/app
COPY ani-rss-application/target/ani-rss.jar ani-rss.jar
ARG VERSION
ARG REVISION
ARG CREATED
ARG JAR_SHA256
RUN test -n "$VERSION" && test -n "$REVISION" && test -n "$CREATED" && \
    echo "$JAR_SHA256  ani-rss.jar" | sha256sum -c - && \
    test "$(unzip -p ani-rss.jar BOOT-INF/classes/build_info)" = \
         "$(printf 'version=%s\nrevision=%s\ncreated=%s' "$VERSION" "$REVISION" "$CREATED")"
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

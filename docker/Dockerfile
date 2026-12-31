FROM maven:3.9-eclipse-temurin-25@sha256:93b8a14ea2f412782e4e842651273b4d903e35cc496284f178fbbe2d67d00976 AS verifier
COPY docker/VerifyRuntime.java /tmp/VerifyRuntime.java
RUN javac --release 17 -d /verify /tmp/VerifyRuntime.java

FROM eclipse-temurin:25-jre-noble@sha256:e1f573688f5faf6da5726c0edc3a52bfd8b160f512532ba3aa5a37a79d5c9ffb
ENTRYPOINT []

COPY docker/run.sh /run.sh
COPY docker/exec.sh /exec.sh
RUN chmod 755 /run.sh /exec.sh
WORKDIR /usr/app
COPY ani-rss-application/target/ani-rss.jar ani-rss.jar
ARG VERSION
ARG REVISION
ARG CREATED
ARG JAR_SHA256
COPY --from=verifier /verify /verify
RUN \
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

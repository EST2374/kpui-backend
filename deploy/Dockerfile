# The server's image: a small Java runtime made with jlink for exactly the modules the server
# uses, the server's JARs, and nothing else (no shell tools, no package manager in the runtime
# layer beyond Debian's base). Build from the repository's root:
#   docker build -f deploy/Dockerfile -t kpui-backend .

FROM eclipse-temurin:21-jdk-noble AS build
WORKDIR /src
COPY . .
RUN ./gradlew --no-daemon --quiet :server:installDist
# The modules the server and its libraries use. A missing one shows as NoClassDefFoundError at
# start; CI starts the image on both databases to catch that. java.desktop is ImageIO, which
# reads pictures and writes their thumbnails (B9); the server runs it headless.
RUN jlink \
      --add-modules java.base,java.sql,java.naming,java.management,java.logging,java.xml,java.net.http,java.desktop,jdk.unsupported,jdk.crypto.ec,jdk.zipfs \
      --strip-debug --no-man-pages --no-header-files --compress=zip-6 \
      --output /runtime

FROM debian:trixie-slim
COPY --from=build /runtime /opt/java
COPY --from=build /src/server/build/install/kpui-backend /opt/kpui-backend
# An unprivileged user of its own; /data is the only place it writes (SQLite, blobs, uploads).
RUN useradd --system --uid 10001 --home-dir /data kpui \
    && mkdir /data && chown kpui /data
USER kpui
# The name this image is published under, which `kpui-backend setup` writes into the installation.
ARG KPUI_IMAGE=kpui-backend:dev
ENV JAVA_HOME=/opt/java \
    PATH=/opt/kpui-backend/bin:/opt/java/bin:$PATH \
    KPUI_DATA_DIR=/data \
    KPUI_IMAGE=$KPUI_IMAGE
VOLUME /data
EXPOSE 8080
ENTRYPOINT ["/opt/kpui-backend/bin/kpui-backend"]

# syntax=docker/dockerfile:1

FROM node:24.24.0-alpine3.25 AS ui
WORKDIR /src/ui
COPY ui/package.json ui/package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci
COPY ui/ ./
RUN npm run build

FROM eclipse-temurin:21.0.13.1_2-jdk-alpine-3.24 AS jar
# A runtime with only what is used. The ready-made JRE image leaves out jdk.random, which freshet needs.
RUN jlink --add-modules java.se,jdk.crypto.ec,jdk.httpserver,jdk.management,jdk.random,jdk.unsupported \
    --strip-debug --no-header-files --no-man-pages --compress zip-6 --output /jre
WORKDIR /src
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
COPY runtime/ runtime/
COPY simkit/ simkit/
COPY raft/ raft/
COPY hydro/ hydro/
COPY engine/ engine/
COPY node/ node/
# Tests are skipped here on purpose. They run in CI's `java` job, or with `./mvnw verify`.
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -ntp -pl node -am package -DskipTests

FROM alpine:3.24.4
# A named volume mounted on /data takes over its owner, so the process can write there without being root.
RUN addgroup -S -g 10001 freshet \
    && adduser -S -D -H -u 10001 -G freshet freshet \
    && install -d -o freshet -g freshet /data
COPY --from=jar /jre /opt/java
COPY deploy/entrypoint.sh /app/entrypoint.sh
COPY --from=jar /src/node/target/freshet.jar /app/freshet.jar
COPY --from=ui /src/ui/dist/ /app/ui/
ENV PATH=/opt/java/bin:$PATH FRESHET_DATA_DIR=/data FRESHET_UI_DIR=/app/ui
USER 10001:10001
EXPOSE 7000 8080
ENTRYPOINT ["sh", "/app/entrypoint.sh"]

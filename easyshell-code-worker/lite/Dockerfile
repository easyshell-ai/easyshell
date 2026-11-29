# Context: easyshell-code-worker/. Explicit digest-pinned official Temurin inputs.
ARG CODE_JDK_IMAGE=eclipse-temurin:21.0.9_10-jdk-jammy@sha256:41c8a28993a03b5dd042ce1afc7973c9a98bfbbbd6336eb1e32e673b1718d99c
ARG CODE_JRE_IMAGE=eclipse-temurin:21.0.9_10-jre-jammy@sha256:cc11c035bb25cc709d7b1e3f43cbff15d69e06e2dba23eec431b64627d27e705
FROM ${CODE_JDK_IMAGE} AS worker
ARG CODE_JDK_IMAGE
ARG GRADLE_DISTRIBUTION_SHA256=20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78
WORKDIR /build
COPY gradlew build.gradle.kts settings.gradle.kts ./
COPY gradle/ ./gradle/
COPY gradle.lockfile ./gradle.lockfile
COPY src/ ./src/
COPY gradle/locking.init.gradle ./gradle/locking.init.gradle
RUN printf '%s' "$CODE_JDK_IMAGE" | grep -Eq '^eclipse-temurin:21\.[0-9]+\.[0-9]+_[0-9]+-jdk-[a-z]+@sha256:[a-f0-9]{64}$' \
    && test "${#GRADLE_DISTRIBUTION_SHA256}" = 64 \
    && printf '\ndistributionSha256Sum=%s\n' "$GRADLE_DISTRIBUTION_SHA256" >> gradle/wrapper/gradle-wrapper.properties \
    && sh ./gradlew --no-daemon --dependency-verification strict -I gradle/locking.init.gradle installDist exportResources \
    && test "$(head -n 1 build/isolated-resources/easyshell-resource-version.txt)" = 25.2.4

FROM ${CODE_JRE_IMAGE}
ARG CODE_JRE_IMAGE
RUN printf '%s' "$CODE_JRE_IMAGE" | grep -Eq '^eclipse-temurin:21\.[0-9]+\.[0-9]+_[0-9]+-jre-[a-z]+@sha256:[a-f0-9]{64}$' \
    && apt-get update && DEBIAN_FRONTEND=noninteractive apt-get -y upgrade \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends python3 \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir -p /var/lib/easyshell-code \
    && chown 65532:65532 /var/lib/easyshell-code && chmod 0700 /var/lib/easyshell-code
COPY --from=worker /build/build/install/easyshell-code-worker/lib/ /opt/code-worker/lib/
COPY --from=worker /build/build/isolated-resources/ /opt/code-worker/resources/
COPY lite/supervisor.py lite/entrypoint.py lite/healthcheck.py /opt/code-worker/lite/
RUN chmod 0555 /opt/code-worker/lite/healthcheck.py && chmod -R a-w /opt/code-worker
USER 65532:65532
WORKDIR /tmp
EXPOSE 8080
HEALTHCHECK --interval=15s --timeout=3s --start-period=60s --retries=3 CMD ["/usr/bin/python3", "-I", "/opt/code-worker/lite/healthcheck.py"]
ENTRYPOINT ["/usr/bin/python3", "-I", "/opt/code-worker/lite/entrypoint.py"]

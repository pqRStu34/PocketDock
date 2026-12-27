FROM eclipse-temurin:21-jdk-noble

ENV DEBIAN_FRONTEND=noninteractive
ENV ANDROID_HOME=/opt/android-sdk
ENV ANDROID_SDK_ROOT=/opt/android-sdk
ENV GRADLE_HOME=/opt/gradle-8.8
ENV GO_VERSION=1.24.3
ENV PATH="/opt/gradle-8.8/bin:/usr/local/go/bin:${ANDROID_HOME}/cmdline-tools/latest/bin:${ANDROID_HOME}/platform-tools:${PATH}"

# System dependencies
RUN apt-get update -qq && apt-get install -y --no-install-recommends \
        bash binutils ca-certificates curl e2fsprogs git gzip jq patchelf python3 qemu-utils unzip wget xz-utils zstd \
    && rm -rf /var/lib/apt/lists/*

# Go toolchain (for cross-compiling guest agents)
RUN curl -fsSL "https://go.dev/dl/go${GO_VERSION}.linux-amd64.tar.gz" \
    | tar -xz -C /usr/local

# Gradle 8.8
RUN curl -fsSL "https://services.gradle.org/distributions/gradle-8.8-bin.zip" -o /tmp/gradle.zip \
    && unzip -q /tmp/gradle.zip -d /opt \
    && rm -f /tmp/gradle.zip

# Android SDK 34/35 + Build Tools 34.0.0/35.0.0 + Platform Tools
RUN mkdir -p "${ANDROID_HOME}/cmdline-tools" \
    && curl -fsSL "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip" -o /tmp/cmdtools.zip \
    && unzip -q /tmp/cmdtools.zip -d "${ANDROID_HOME}/cmdline-tools" \
    && mv "${ANDROID_HOME}/cmdline-tools/cmdline-tools" "${ANDROID_HOME}/cmdline-tools/latest" \
    && rm -f /tmp/cmdtools.zip \
    && (yes || true) | sdkmanager --sdk_root="${ANDROID_HOME}" --licenses >/dev/null \
    && sdkmanager --sdk_root="${ANDROID_HOME}" \
        "platform-tools" \
        "platforms;android-34" \
        "platforms;android-35" \
        "build-tools;34.0.0" \
        "build-tools;35.0.0"

# Hugging Face Spaces runs as non-root UID 1000.
# Ubuntu 24.04 (noble) already defines user/group `ubuntu` at UID/GID 1000, so rename it if present.
RUN if id -u 1000 >/dev/null 2>&1; then \
        OLD_USER="$(id -nu 1000)"; \
        OLD_GROUP="$(id -ng 1000)"; \
        if [ "${OLD_USER}" != "user" ]; then usermod -l user -d /home/user -m "${OLD_USER}"; fi; \
        if [ "${OLD_GROUP}" != "user" ]; then groupmod -n user "${OLD_GROUP}"; fi; \
    else \
        useradd -m -u 1000 -s /bin/bash user; \
    fi \
    && mkdir -p /home/user/app /home/user/work /home/user/.gradle \
    && chown -R 1000:1000 /home/user "${ANDROID_HOME}"

USER 1000:1000
ENV HOME=/home/user
ENV GRADLE_USER_HOME=/home/user/.gradle
ENV WORK_DIR=/home/user/work
ENV PORT=7860

WORKDIR /home/user/app
COPY --chown=1000:1000 runner.py /home/user/app/runner.py

EXPOSE 7860

HEALTHCHECK --interval=60s --timeout=5s --start-period=15s --retries=3 \
    CMD curl -fsS http://127.0.0.1:7860/health || exit 1

CMD ["python3", "-u", "/home/user/app/runner.py"]

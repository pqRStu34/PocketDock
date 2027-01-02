FROM python:3.12-slim

ENV DEBIAN_FRONTEND=noninteractive
ENV PYTHONUNBUFFERED=1
ENV POCKETBASE_VERSION=0.40.6

# Minimal runtime deps
RUN apt-get update -qq && apt-get install -y --no-install-recommends \
        ca-certificates curl unzip tzdata \
    && rm -rf /var/lib/apt/lists/*

# Embedded PocketBase binary (used only when external POCKETBASE_URL is not set)
RUN curl -fsSL "https://github.com/pocketbase/pocketbase/releases/download/v${POCKETBASE_VERSION}/pocketbase_${POCKETBASE_VERSION}_linux_amd64.zip" -o /tmp/pb.zip \
    && unzip -q /tmp/pb.zip pocketbase -d /usr/local/bin \
    && chmod +x /usr/local/bin/pocketbase \
    && rm -f /tmp/pb.zip

COPY requirements.txt /tmp/requirements.txt
RUN pip install --no-cache-dir -r /tmp/requirements.txt && rm -f /tmp/requirements.txt

# Hugging Face Spaces runs as non-root UID 1000.
RUN if id -u 1000 >/dev/null 2>&1; then \
        OLD_USER="$(id -nu 1000)"; \
        OLD_GROUP="$(id -ng 1000)"; \
        if [ "${OLD_USER}" != "user" ]; then usermod -l user -d /home/user -m "${OLD_USER}"; fi; \
        if [ "${OLD_GROUP}" != "user" ]; then groupmod -n user "${OLD_GROUP}"; fi; \
    else \
        useradd -m -u 1000 -s /bin/bash user; \
    fi \
    && mkdir -p /home/user/app /home/user/data \
    && chown -R 1000:1000 /home/user

USER 1000:1000
ENV HOME=/home/user
ENV DATA_DIR=/home/user/data
ENV PORT=7860

WORKDIR /home/user/app
COPY --chown=1000:1000 mangadex_sync /home/user/app/mangadex_sync
COPY --chown=1000:1000 space_server.py /home/user/app/space_server.py

EXPOSE 7860

HEALTHCHECK --interval=60s --timeout=5s --start-period=20s --retries=3 \
    CMD curl -fsS http://127.0.0.1:7860/health || exit 1

CMD ["python3", "-u", "/home/user/app/space_server.py"]

FROM python:3.12-slim

# ffmpeg decodes whatever Plex serves (FLAC, MP3, AAC, ...) for the built-in player.
RUN apt-get update \
 && apt-get install -y --no-install-recommends ffmpeg ca-certificates \
 && rm -rf /var/lib/apt/lists/*

WORKDIR /srv
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY app ./app

# Git commit (set by CI); shown in the admin.
ARG HC_VERSION=dev
ENV HC_VERSION=${HC_VERSION}

ENV HC_DATA=/data HC_PORT=8080
VOLUME /data
# 8080 admin UI/API; 32500+ one Plex player endpoint per Plex Home user
EXPOSE 8080 32500-32507
CMD ["python", "-m", "app.main"]

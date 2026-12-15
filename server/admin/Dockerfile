# librespot: the open-source Spotify Connect client behind HouseCast's Spotify
# receiver. Built on the same Debian release as the runtime image (same glibc
# and libssl).
FROM rust:1-slim-trixie AS librespot
ARG LIBRESPOT_VERSION=0.8.0
RUN apt-get update \
 && apt-get install -y --no-install-recommends build-essential pkg-config libssl-dev \
 && rm -rf /var/lib/apt/lists/*
# Only the pipe backend (always built in) and built-in mDNS discovery; no
# ALSA/PulseAudio, no avahi daemon needed.
RUN cargo install librespot --version ${LIBRESPOT_VERSION} --locked --root /out \
      --no-default-features --features "native-tls,with-libmdns"

FROM python:3.12-slim-trixie

# ffmpeg decodes whatever Plex serves (FLAC, MP3, AAC, ...) for the built-in player.
RUN apt-get update \
 && apt-get install -y --no-install-recommends ffmpeg ca-certificates \
 && rm -rf /var/lib/apt/lists/*

WORKDIR /srv
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY --from=librespot /out/bin/librespot /usr/local/bin/librespot
COPY app ./app

# Git commit (set by CI); shown in the admin.
ARG HC_VERSION=dev
ENV HC_VERSION=${HC_VERSION}

ENV HC_DATA=/data HC_PORT=8080
VOLUME /data
# 8080 admin UI/API; 32500+ one Plex player endpoint per Plex Home user;
# Spotify Connect: mDNS 5353/udp + a zeroconf HTTP port (HC_SPOTIFY_ZEROCONF_PORT)
EXPOSE 8080 32500-32507
CMD ["python", "-m", "app.main"]

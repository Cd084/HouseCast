# Plexamp headless, with its ALSA output redirected into the Snapcast FIFO.
FROM node:20-bookworm-slim

RUN apt-get update \
 && apt-get install -y --no-install-recommends libasound2 libasound2-plugins alsa-utils bzip2 ca-certificates curl \
 && rm -rf /var/lib/apt/lists/*

# Pin with --build-arg PLEXAMP_VERSION=4.13.2, or leave as "latest" to read
# plexamp.plex.tv/headless/version.json at build time.
ARG PLEXAMP_VERSION=latest
RUN set -eu; \
    if [ "$PLEXAMP_VERSION" = "latest" ]; then \
      url=$(curl -fsSL https://plexamp.plex.tv/headless/version.json | sed -n 's/.*"updateUrl": *"\([^"]*\)".*/\1/p'); \
    else \
      url="https://plexamp.plex.tv/headless/Plexamp-Linux-headless-v${PLEXAMP_VERSION}.tar.bz2"; \
    fi; \
    echo "Downloading $url"; \
    curl -fsSL "$url" -o /tmp/plexamp.tar.bz2; \
    tar -xjf /tmp/plexamp.tar.bz2 -C /; \
    rm /tmp/plexamp.tar.bz2; \
    test -f /plexamp/js/index.js

COPY asound.conf /etc/asound.conf.in
COPY entrypoint.sh /entrypoint.sh
RUN chmod +x /entrypoint.sh

# Plexamp keeps its claim/sign-in state here; mount a volume so it survives rebuilds.
VOLUME /root/.local/share/Plexamp

EXPOSE 32500 20000
ENTRYPOINT ["/entrypoint.sh"]

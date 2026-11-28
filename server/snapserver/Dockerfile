# Snapcast server from Debian's package (no third-party image).
FROM debian:trixie-slim

RUN apt-get update \
 && apt-get install -y --no-install-recommends snapserver ca-certificates \
 && rm -rf /var/lib/apt/lists/*

COPY snapserver.conf /etc/snapserver.conf.in
COPY entrypoint.sh /entrypoint.sh
RUN chmod +x /entrypoint.sh

# 1704 audio stream, 1705 JSON-RPC (TCP), 1780 JSON-RPC (HTTP/WebSocket)
EXPOSE 1704 1705 1780
ENTRYPOINT ["/entrypoint.sh"]

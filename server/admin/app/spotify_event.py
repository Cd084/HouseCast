"""librespot --onevent hook: forwards the event (passed in environment
variables) to the HouseCast admin over UDP on localhost. Stdlib only, so it
starts fast; librespot runs it once per event."""
import json
import os
import socket

KEYS = (
    "PLAYER_EVENT", "TRACK_ID", "NAME", "ARTISTS", "ALBUM", "SHOW_NAME", "COVERS", "DURATION_MS",
    "POSITION_MS", "USER_NAME", "CLIENT_NAME", "VOLUME",
)

msg = {k: os.environ[k] for k in KEYS if k in os.environ}
if msg.get("PLAYER_EVENT"):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.sendto(json.dumps(msg).encode()[:60000], ("127.0.0.1", int(os.environ.get("HC_SPOTIFY_EVENT_PORT", "5099"))))

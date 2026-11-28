"""Now-playing and transport control for a Plexamp headless instance.

Plexamp headless speaks the Plex Companion player API on port 32500:
  GET /player/timeline/poll?wait=1&commandID=N&includeMetadata=1  (long poll)
  GET /player/playback/{play,pause,skipNext,skipPrevious,stop}?commandID=N
This is best effort: if Plexamp changes it, the admin UI just shows
"unknown" and everything else keeps working.
"""
from __future__ import annotations

import asyncio
import itertools
import logging
import uuid
import xml.etree.ElementTree as ET
from typing import Any, Awaitable, Callable

import httpx

log = logging.getLogger("housecast.plexamp")

CLIENT_ID = "housecast-admin-" + uuid.uuid5(uuid.NAMESPACE_DNS, "housecast").hex[:12]


class PlexampLink:
    def __init__(self, name: str, base_url: str, token: str | None = None):
        self.name = name
        self.base_url = base_url.rstrip("/")
        self.token = token
        self.now_playing: dict[str, Any] = {"state": "unknown"}
        self.reachable = False
        self._cmd = itertools.count(1)
        self._http = httpx.AsyncClient(timeout=httpx.Timeout(40.0, connect=5.0))
        # Called with this link when playback starts (state -> playing).
        self.on_started: Callable[["PlexampLink"], Awaitable[None]] | None = None

    def _headers(self) -> dict[str, str]:
        h = {
            "X-Plex-Client-Identifier": CLIENT_ID,
            "X-Plex-Device-Name": "HouseCast Admin",
            "X-Plex-Product": "HouseCast",
            "Accept": "application/xml",
        }
        if self.token:
            h["X-Plex-Token"] = self.token
        return h

    async def run(self) -> None:
        while True:
            try:
                r = await self._http.get(
                    f"{self.base_url}/player/timeline/poll",
                    params={"wait": 1, "commandID": next(self._cmd), "includeMetadata": 1, "type": "music"},
                    headers=self._headers(),
                )
                r.raise_for_status()
                before = self.now_playing.get("state")
                self.now_playing = parse_timeline(r.text, self.base_url)
                self.reachable = True
                if self.now_playing.get("state") == "playing" and before not in ("playing", "unknown") and self.on_started:
                    try:
                        await self.on_started(self)
                    except Exception:
                        log.exception("on_started failed")
            except (httpx.HTTPError, ET.ParseError) as e:
                if self.reachable:
                    log.warning("plexamp %s unreachable: %s", self.name, e)
                self.reachable = False
                self.now_playing = {"state": "unknown"}
                await asyncio.sleep(5)

    async def command(self, action: str) -> None:
        allowed = {"play", "pause", "skipNext", "skipPrevious", "stop"}
        if action not in allowed:
            raise ValueError(f"unsupported action {action}")
        r = await self._http.get(
            f"{self.base_url}/player/playback/{action}",
            params={"type": "music", "commandID": next(self._cmd)},
            headers=self._headers(),
            timeout=5.0,
        )
        r.raise_for_status()


def parse_timeline(xml_text: str, base_url: str) -> dict[str, Any]:
    root = ET.fromstring(xml_text)
    tl = None
    for t in root.iter("Timeline"):
        if t.get("type") == "music":
            tl = t
            break
    if tl is None:
        return {"state": "stopped"}
    out: dict[str, Any] = {
        "state": tl.get("state", "stopped"),
        "time_ms": _int(tl.get("time")),
        "duration_ms": _int(tl.get("duration")),
        "volume": _int(tl.get("volume")),
    }
    track = tl.find("Track")
    if track is not None:
        out.update(
            title=track.get("title"),
            artist=track.get("originalTitle") or track.get("grandparentTitle"),
            album=track.get("parentTitle"),
            year=track.get("parentYear"),
        )
        thumb = track.get("thumb") or track.get("parentThumb")
        # Art lives on the Plex Media Server the timeline points at.
        server = _server_base(tl)
        token = tl.get("token")
        if thumb and server:
            out["art"] = f"{server}/photo/:/transcode?width=300&height=300&url={thumb}" + (
                f"&X-Plex-Token={token}" if token else ""
            )
    return out


def _server_base(tl: ET.Element) -> str | None:
    addr, port = tl.get("address"), tl.get("port")
    if not addr or not port:
        return None
    return f"{tl.get('protocol', 'http')}://{addr}:{port}"


def _int(v: str | None) -> int | None:
    try:
        return int(v) if v is not None else None
    except ValueError:
        return None

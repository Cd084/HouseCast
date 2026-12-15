"""Spotify Connect receiver: HouseCast shows up in every Spotify app on the LAN.

librespot (open-source Spotify Connect client) does the Spotify side and
writes raw 44.1 kHz PCM to stdout. ffmpeg resamples it to the Snapcast stream's
48 kHz, and we write it into the same FIFO as the Plex player.

Last cast wins, both ways:
  * audio arriving from librespot claims the speakers, which pauses Plex;
  * a Plex cast claims them back, and we restart librespot. That drops the
    Spotify session, so the Spotify app stops showing HouseCast as playing
    (librespot has no "pause" you can send it from outside).

librespot reports what it's playing through --onevent: it runs
spotify_event.py, which forwards the event over UDP to this process.

Needs Spotify Premium (Spotify only allows Connect playback on Premium).
"""
from __future__ import annotations

import asyncio
import json
import logging
import os
import shutil
import subprocess
import sys
import threading
import time
from pathlib import Path
from typing import Any, Callable

from .output import BYTES_PER_MS, CHUNK, Output

log = logging.getLogger("housecast.spotify")

SOURCE = "spotify"
EVENT_SCRIPT = Path(__file__).with_name("spotify_event.py")
# Audio written to the FIFO is heard about this much later (see plexplayer).
OUTPUT_LAG_MS = int(os.environ.get("HC_PLAYER_LAG_MS", "1300"))


class SpotifyReceiver:
    def __init__(
        self,
        output: Output,
        name: str,
        cache_dir: Path,
        event_port: int,
        bitrate: int = 320,
        initial_volume: int = 100,
        zeroconf_port: int = 0,
        binary: str = "librespot",
    ):
        self.output = output
        self.name = name
        self.cache_dir = cache_dir
        self.event_port = event_port
        self.bitrate = bitrate
        self.initial_volume = initial_volume
        self.zeroconf_port = zeroconf_port
        self.binary = shutil.which(binary) or ""
        self.loop: asyncio.AbstractEventLoop | None = None
        self._gen = 0
        self._procs: list[subprocess.Popen] = []
        self._plock = threading.Lock()
        self.state = "idle"  # idle (no one connected) | connected | playing | paused
        self.error = ""
        self.user = ""
        self.client = ""
        self.volume = initial_volume
        self.track: dict[str, Any] = {}
        self._pos_ms = 0
        self._pos_at = 0.0
        self._audio_at = 0.0
        output.on_lost(SOURCE, self._lost)

    @property
    def enabled(self) -> bool:
        return bool(self.binary)

    # ---- process management

    def _cmd(self) -> list[str]:
        cmd = [
            self.binary,
            "--name", self.name,
            "--device-type", "speaker",
            "--backend", "pipe",  # no --device: raw PCM on stdout
            "--format", "S16",
            "--bitrate", str(self.bitrate),
            "--initial-volume", str(self.initial_volume),
            "--cache", str(self.cache_dir),  # remembers the last user's login
            "--disable-audio-cache",
            "--onevent", f"{sys.executable} {EVENT_SCRIPT}",
        ]
        if self.zeroconf_port:
            cmd += ["--zeroconf-port", str(self.zeroconf_port)]
        return cmd

    def _start(self) -> int:
        """Start librespot | ffmpeg and the reader thread. Returns its generation."""
        self.cache_dir.mkdir(parents=True, exist_ok=True)
        env = {**os.environ, "HC_SPOTIFY_EVENT_PORT": str(self.event_port)}
        with self._plock:
            self._gen += 1
            gen = self._gen
            lib = subprocess.Popen(self._cmd(), stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env)
            ff = subprocess.Popen(
                [
                    "ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error",
                    "-probesize", "32", "-analyzeduration", "0", "-fflags", "nobuffer",
                    "-f", "s16le", "-ar", "44100", "-ac", "2", "-i", "pipe:0",
                    "-af", "aresample=48000", "-f", "s16le", "-ar", "48000", "-ac", "2",
                    "-flush_packets", "1", "pipe:1",
                ],
                stdin=lib.stdout,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
            )
            assert lib.stdout is not None
            lib.stdout.close()  # ffmpeg holds it now
            self._procs = [lib, ff]
        threading.Thread(target=self._log_stderr, args=(lib,), daemon=True, name=f"spotlog{gen}").start()
        threading.Thread(target=self._read, args=(gen, ff), daemon=True, name=f"spot{gen}").start()
        log.info("Spotify Connect receiver %r started", self.name)
        return gen

    def _kill(self) -> None:
        with self._plock:
            self._gen += 1
            procs, self._procs = self._procs, []
        for p in procs:
            if p.poll() is None:
                p.terminate()
        for p in procs:
            try:
                p.wait(timeout=3)
            except subprocess.TimeoutExpired:
                p.kill()

    def _log_stderr(self, proc: subprocess.Popen) -> None:
        assert proc.stderr is not None
        for raw in proc.stderr:
            line = raw.decode(errors="replace").rstrip()
            if line:
                log.info("librespot: %s", line)

    def _read(self, gen: int, ff: subprocess.Popen) -> None:
        """librespot only writes while playing (nothing while paused), and
        the FIFO's back-pressure paces it, just like the Plex pump."""
        assert ff.stdout is not None
        fd = ff.stdout.fileno()
        buf = b""
        while gen == self._gen:
            try:
                data = os.read(fd, CHUNK * 4)
            except OSError:
                break
            if not data:
                break
            self._audio_at = time.monotonic()
            buf += data
            while len(buf) >= CHUNK and gen == self._gen:
                piece, buf = buf[:CHUNK], buf[CHUNK:]
                if not self.output.owns(SOURCE):
                    # Someone pressed play in Spotify: last cast wins.
                    with self._plock:
                        if gen != self._gen:
                            break
                        self.output.claim(SOURCE)
                try:
                    if not self.output.write(SOURCE, piece):
                        # Lost the speakers mid-chunk; we're being restarted.
                        time.sleep(len(piece) / BYTES_PER_MS / 1000)
                except OSError as e:
                    log.warning("fifo write failed (%s); reopening", e)
                    time.sleep(0.5)
        log.info("Spotify audio pipe closed")

    async def run(self) -> None:
        self.loop = asyncio.get_running_loop()
        if not self.enabled:
            self.error = "librespot not installed"
            log.warning("librespot not found; Spotify Connect is off")
            return
        await self.loop.create_datagram_endpoint(
            lambda: _EventProtocol(self._event), local_addr=("127.0.0.1", self.event_port)
        )
        await asyncio.to_thread(self._start)
        # Keep librespot alive (it exits on some network errors).
        while True:
            await asyncio.sleep(5)
            with self._plock:
                procs = list(self._procs)
            if procs and procs[0].poll() is not None:
                log.warning("librespot exited with %s; restarting", procs[0].returncode)
                self.error = f"librespot exited ({procs[0].returncode}); restarted"
                await asyncio.to_thread(self._restart)

    def _restart(self) -> None:
        self._kill()
        self._reset_state()
        time.sleep(1)
        self._start()

    def _reset_state(self) -> None:
        self.state, self.user, self.client, self.track = "idle", "", "", {}

    # ---- last cast wins

    def _lost(self, new_owner: str) -> None:
        """Plex took the speakers: drop the Spotify session."""
        log.info("%s took over the speakers; disconnecting Spotify", new_owner)
        with self._plock:
            self._gen += 1  # the reader stops now, so no in-flight chunk can claim them back
        threading.Thread(target=self._restart, daemon=True, name="spotrestart").start()

    def stop(self) -> None:
        """From the admin UI: stop Spotify on the speakers."""
        self.output.release(SOURCE)
        threading.Thread(target=self._restart, daemon=True, name="spotrestart").start()

    # ---- events from librespot

    def _event(self, ev: dict[str, str]) -> None:
        kind = ev.get("PLAYER_EVENT", "")
        if kind == "session_connected":
            self.user, self.state = ev.get("USER_NAME", ""), "connected"
            self.error = ""
            log.info("Spotify: %s connected", self.user)
        elif kind == "session_disconnected":
            log.info("Spotify: %s disconnected", ev.get("USER_NAME", ""))
            self._reset_state()
            self.output.release(SOURCE)
        elif kind == "session_client_changed":
            self.client = ev.get("CLIENT_NAME", "")
        elif kind == "track_changed":
            covers = [c for c in ev.get("COVERS", "").split("\n") if c]
            self.track = {
                "title": ev.get("NAME", ""),
                "artist": ", ".join(a for a in ev.get("ARTISTS", ev.get("SHOW_NAME", "")).split("\n") if a),
                "album": ev.get("ALBUM", ""),
                "duration_ms": int(ev.get("DURATION_MS", "0") or 0),
                "art": covers[0] if covers else "",
            }
        elif kind in ("playing", "paused", "seeked", "position_correction"):
            self._pos_ms = int(ev.get("POSITION_MS", "0") or 0)
            self._pos_at = time.monotonic()
            if kind in ("playing", "paused"):
                self.state = kind
        elif kind == "stopped":
            self.state = "connected" if self.user else "idle"
        elif kind == "volume_changed":
            # librespot volume is 0..65535
            self.volume = round(int(ev.get("VOLUME", "0") or 0) * 100 / 65535)

    # ---- for the admin UI

    def now_playing(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "state": {"playing": "playing", "paused": "paused"}.get(self.state, "stopped"),
            "volume": self.volume,
            "reachable": self.enabled,
            "source": "spotify",
            "on_speakers": self.output.owns(SOURCE),
            "controls": ["stop"],
        }
        if self.state in ("playing", "paused") and self.track:
            pos = self._pos_ms
            if self.state == "playing":
                pos += int((time.monotonic() - self._pos_at) * 1000) - OUTPUT_LAG_MS
            out.update(self.track)
            out["time_ms"] = max(0, pos)
            out["cast_by"] = self.client or self.user or None
        if self.error:
            out["error"] = self.error
        out["note"] = (
            f"Spotify Connect · {('signed in: ' + self.user) if self.user else 'pick ' + repr(self.name) + ' in any Spotify app (Premium)'}"
            if self.enabled else "Spotify Connect off (librespot not installed)"
        )
        return out


class _EventProtocol(asyncio.DatagramProtocol):
    def __init__(self, handler: Callable[[dict[str, str]], None]):
        self.handler = handler

    def datagram_received(self, data: bytes, addr: Any) -> None:
        try:
            ev = json.loads(data)
        except ValueError:
            return
        if isinstance(ev, dict):
            try:
                self.handler({str(k): str(v) for k, v in ev.items()})
            except Exception:
                log.exception("bad Spotify event %s", ev.get("PLAYER_EVENT"))

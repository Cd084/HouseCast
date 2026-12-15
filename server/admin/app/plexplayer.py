"""HouseCast's own Plex player (Plex Companion protocol).

Why not Plexamp headless: Plex only offers a cast target to the account that
owns it, and Plexamp headless refuses to sign in to accounts without Plex
Pass, which managed Plex Home users never have. So HouseCast registers one
"virtual player" per Plex Home user (via the admin's switch-user API, no
account changes), each on its own port, all driving ONE audio engine. Whoever
casts last takes over the speakers.

Pipeline: controller (Plexamp / Plex app / DukeBoxarr) sends playMedia with
its Plex server address, a token, and a play queue -> we fetch the queue,
ffmpeg decodes each track to 48 kHz/16-bit/stereo PCM -> we write it into the
Snapcast FIFO -> every node plays it in sync.

Endpoints served on each virtual player's port:
  /resources, /player/timeline/{poll,subscribe,unsubscribe},
  /player/playback/{playMedia,play,pause,stop,skipNext,skipPrevious,skipTo,
                    seekTo,stepForward,stepBack,setParameters,refreshPlayQueue}
"""
from __future__ import annotations

import asyncio
import contextlib
import logging
import os
import queue
import subprocess
import tempfile
import threading
import time
import uuid
import warnings
from dataclasses import dataclass, field
from typing import Any, Callable
from urllib.parse import parse_qs, urlencode, urlsplit
from xml.sax.saxutils import quoteattr

import httpx

from .output import BYTES_PER_MS, CHUNK, Output

with warnings.catch_warnings():
    warnings.simplefilter("ignore", DeprecationWarning)
    import audioop  # stdlib until 3.13; plenty for a volume multiply

log = logging.getLogger("housecast.player")
DEBUG = os.environ.get("HC_PLAYER_DEBUG", "").lower() in ("1", "true", "yes")

PRODUCT = "HouseCast"
VERSION = "1.0"
# Audio written to the FIFO is heard roughly this much later (FIFO + Snapcast
# buffer). Used so the reported position matches what you hear.
OUTPUT_LAG_MS = int(os.environ.get("HC_PLAYER_LAG_MS", "1300"))
CAPABILITIES = "timeline,playback,playqueues"
CONTROLLABLE = "playPause,stop,volume,shuffle,repeat,seekTo,skipPrevious,skipNext,stepBack,stepForward"


# ---------------------------------------------------------------- audio engine


class AudioEngine:
    """Decodes one URL at a time with ffmpeg and pumps PCM into the FIFO.

    Two threads per track:
      * decoder: reads ffmpeg's output as fast as it comes into a read-ahead
        queue (up to READAHEAD_S seconds), so a slow or stalled HTTP fetch from
        Plex doesn't starve the speakers;
      * pump: writes the queue into the FIFO; the FIFO's back-pressure
        (snapserver reads it in real time) paces playback.
    """

    READAHEAD_S = 60

    SOURCE = "plex"

    def __init__(self, output: Output, on_end: Callable[[int, bool], None]):
        self.output = output
        self.on_end = on_end  # (generation, failed) -- called from the pump thread
        self._lock = threading.Lock()
        self._proc: subprocess.Popen | None = None
        self._gen = 0
        self._paused = threading.Event()
        self.volume = 1.0
        self.base_ms = 0
        self.bytes_out = 0
        self.started_at = 0.0
        self.stalls = 0  # times the read-ahead ran dry mid-track

    def position_ms(self) -> int:
        # Never report less than where we were asked to start.
        return self.base_ms + max(0, self.bytes_out // BYTES_PER_MS - OUTPUT_LAG_MS)

    def play(self, url: str, offset_ms: int = 0, paused: bool = False) -> int:
        with self._lock:
            self._kill()
            self._gen += 1
            gen = self._gen
            self.base_ms = offset_ms
            self.bytes_out = 0
            self.started_at = time.monotonic()
            (self._paused.set if paused else self._paused.clear)()
            cmd = ["ffmpeg", "-nostdin", "-hide_banner", "-loglevel", "error"]
            if url.startswith("http"):
                cmd += ["-reconnect", "1", "-reconnect_streamed", "1", "-reconnect_delay_max", "5"]
            if offset_ms:
                cmd += ["-ss", f"{offset_ms / 1000:.3f}"]
            cmd += ["-i", url, "-vn", "-f", "s16le", "-ar", "48000", "-ac", "2", "-"]
            # stderr to a file: an unread pipe would eventually block ffmpeg.
            err = tempfile.TemporaryFile()
            self._proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=err)
            proc = self._proc
        q: queue.Queue[bytes | None] = queue.Queue(maxsize=self.READAHEAD_S * 1000 // 20)
        threading.Thread(target=self._decode, args=(gen, proc, q), daemon=True, name=f"dec{gen}").start()
        threading.Thread(target=self._pump, args=(gen, proc, q, err), daemon=True, name=f"pump{gen}").start()
        return gen

    def pause(self, paused: bool) -> None:
        (self._paused.set if paused else self._paused.clear)()

    def stop(self) -> None:
        with self._lock:
            self._gen += 1
            self._kill()

    def _kill(self) -> None:
        if self._proc and self._proc.poll() is None:
            self._proc.kill()
        self._proc = None

    def _decode(self, gen: int, proc: subprocess.Popen, q: "queue.Queue[bytes | None]") -> None:
        assert proc.stdout is not None
        buf = b""
        try:
            while gen == self._gen:
                data = proc.stdout.read(CHUNK * 16)
                if not data:
                    break
                buf += data
                while len(buf) >= CHUNK:
                    piece, buf = buf[:CHUNK], buf[CHUNK:]
                    while gen == self._gen:
                        try:
                            q.put(piece, timeout=0.5)
                            break
                        except queue.Full:
                            continue
        except Exception:
            log.exception("decoder crashed")
        if buf and gen == self._gen:
            with contextlib.suppress(queue.Full):
                q.put(buf, timeout=1)
        with contextlib.suppress(queue.Full):
            q.put(None, timeout=1)

    def _pump(self, gen: int, proc: subprocess.Popen, q: "queue.Queue[bytes | None]", err) -> None:  # type: ignore[no-untyped-def]
        failed = False
        last_write = 0.0
        try:
            while True:
                while self._paused.is_set() and gen == self._gen:
                    time.sleep(0.05)
                if gen != self._gen:
                    return
                t0 = time.monotonic()
                try:
                    data = q.get(timeout=30)
                except queue.Empty:
                    log.warning("no audio from ffmpeg for 30 s; giving up on this track")
                    break
                waited = time.monotonic() - t0
                if waited > 0.1 and self.bytes_out > 0 and data is not None:
                    self.stalls += 1
                    log.warning("read-ahead ran dry for %d ms (Plex fetch/decoder too slow)", waited * 1000)
                if data is None:
                    break
                if gen != self._gen:
                    return
                if self.volume < 0.999:
                    data = audioop.mul(data, 2, self.volume)
                tw = time.monotonic()
                try:
                    # Another source (Spotify) owns the speakers: hold this
                    # chunk until the player pauses us or takes them back.
                    while not self.output.write(self.SOURCE, data):
                        if gen != self._gen:
                            return
                        time.sleep(0.05)
                        tw = time.monotonic()
                except OSError as e:
                    log.warning("fifo write failed (%s); reopening", e)
                    time.sleep(0.5)
                    continue
                now = time.monotonic()
                if last_write and now - last_write > 0.1:
                    log.warning("pump gap %d ms (queue wait %d ms, write blocked %d ms, queued %d chunks)",
                                (now - last_write) * 1000, waited * 1000, (now - tw) * 1000, q.qsize())
                last_write = now
                self.bytes_out += len(data)
            if gen != self._gen:
                return
            with contextlib.suppress(subprocess.TimeoutExpired):
                proc.wait(timeout=5)
            if proc.returncode not in (0, None) or self.bytes_out == 0:
                err.seek(0)
                msg = err.read().decode(errors="replace").strip()
                log.warning("ffmpeg exited %s after %d ms: %s", proc.returncode, self.bytes_out // BYTES_PER_MS, msg[-400:])
                failed = self.bytes_out == 0
        except Exception:
            log.exception("audio pump crashed")
            failed = True
        finally:
            with contextlib.suppress(Exception):
                err.close()
        if gen == self._gen:
            self.on_end(gen, failed)


# ---------------------------------------------------------------- player state


@dataclass
class Server:
    base: str  # e.g. https://192-168-129-55.xxx.plex.direct:32400
    token: str
    machine_id: str
    address: str
    port: str
    protocol: str


@dataclass
class Subscriber:
    url: str
    client_id: str
    command_id: str
    last_ok: float = field(default_factory=time.time)


class HouseCastPlayer:
    """The one real player. Virtual players (one per Plex user) all control it."""

    def __init__(self, output: Output, name: str):
        self.name = name
        self.loop: asyncio.AbstractEventLoop | None = None
        self.output = output
        self.engine = AudioEngine(output, self._ended_threadsafe)
        output.on_lost(AudioEngine.SOURCE, self._lost_threadsafe)
        self.http = httpx.AsyncClient(timeout=httpx.Timeout(15.0, connect=5.0), verify=False)
        self.state = "stopped"  # playing | paused | stopped | buffering
        self.server: Server | None = None
        self.queue: list[dict[str, Any]] = []
        self.index = -1
        self.pq_id: str | None = None
        self.pq_version = "1"
        self.container_key = ""
        self.shuffle = 0
        self.repeat = 0  # 0 off, 1 one, 2 all
        self.volume = 100
        self.controller_vp: VirtualPlayer | None = None  # who cast last
        self._gen = 0
        self._changed = asyncio.Event()
        self._fail_streak = 0
        self.subscribers: dict[str, Subscriber] = {}
        self._lock = asyncio.Lock()

    # ---- helpers

    @property
    def current(self) -> dict[str, Any] | None:
        return self.queue[self.index] if 0 <= self.index < len(self.queue) else None

    def _bump(self) -> None:
        self._changed.set()
        self._changed = asyncio.Event()
        if self.loop:
            self.loop.create_task(self._push_all())
            self.loop.create_task(self._report_pms())

    async def wait_change(self, timeout: float) -> None:
        ev = self._changed
        with contextlib.suppress(asyncio.TimeoutError):
            await asyncio.wait_for(ev.wait(), timeout)

    def _pms_headers(self) -> dict[str, str]:
        vp = self.controller_vp
        return {
            "X-Plex-Client-Identifier": vp.identifier if vp else "housecast",
            "X-Plex-Product": PRODUCT,
            "X-Plex-Version": VERSION,
            "X-Plex-Device-Name": self.name,
            "X-Plex-Platform": "Linux",
            "X-Plex-Provides": "player",
            "Accept": "application/json",
        }

    async def _pms_get(self, path: str, **params: Any) -> dict[str, Any]:
        assert self.server
        params["X-Plex-Token"] = self.server.token
        r = await self.http.get(self.server.base + path, params=params, headers=self._pms_headers())
        r.raise_for_status()
        return r.json().get("MediaContainer", {})

    # ---- commands

    async def play_media(self, vp: "VirtualPlayer", q: dict[str, str]) -> None:
        async with self._lock:
            proto = q.get("protocol", "http")
            address, port = q.get("address", ""), q.get("port", "32400")
            if not address:
                raise ValueError("playMedia without server address")
            self.server = Server(
                base=f"{proto}://{address}:{port}",
                token=q.get("token", ""),
                machine_id=q.get("machineIdentifier", ""),
                address=address,
                port=port,
                protocol=proto,
            )
            self.controller_vp = vp
            key = q.get("key", "")
            offset = int(float(q.get("offset", "0") or 0))
            ck = q.get("containerKey", "")
            if ck.startswith("/playQueues/"):
                self.pq_id = ck.split("/")[2].split("?")[0]
                # Report it the way Plexamp does: no query string.
                self.container_key = f"/playQueues/{self.pq_id}"
                await self._load_queue()
                sel = None
                for i, it in enumerate(self.queue):
                    if it.get("key") == key or (key and it.get("ratingKey") == key.rsplit("/", 1)[-1]):
                        if sel is None or str(it.get("playQueueItemID")) == str(self._selected_id):
                            sel = i
                self.index = sel if sel is not None else self._selected_index()
            else:
                # A single item without a play queue.
                self.pq_id, self.container_key = None, ""
                md = await self._pms_get(key)
                self.queue = md.get("Metadata", [])[:1]
                self.index = 0 if self.queue else -1
            log.info("%s cast: %d items, starting at #%d", vp.user_title, len(self.queue), self.index)
            self._fail_streak = 0
            # Controllers hand over paused=1 and then send play themselves.
            await self._start_current(offset, paused=q.get("paused") == "1")

    _selected_id: Any = None

    def _selected_index(self) -> int:
        for i, it in enumerate(self.queue):
            if str(it.get("playQueueItemID")) == str(self._selected_id):
                return i
        return 0 if self.queue else -1

    async def _load_queue(self, center: Any = None) -> None:
        params: dict[str, Any] = {"own": 1, "window": 200, "includeChapters": 0}
        if center is not None:
            params["center"] = center
        mc = await self._pms_get(f"/playQueues/{self.pq_id}", **params)
        self.queue = [m for m in mc.get("Metadata", []) if m.get("Media")]
        self._selected_id = mc.get("playQueueSelectedItemID")
        self.pq_version = str(mc.get("playQueueVersion", "1"))
        self.shuffle = 1 if mc.get("playQueueShuffled") else 0

    async def refresh_queue(self) -> None:
        if not self.pq_id:
            return
        async with self._lock:
            cur = self.current
            cur_id = cur.get("playQueueItemID") if cur else None
            await self._load_queue(center=cur_id)
            for i, it in enumerate(self.queue):
                if it.get("playQueueItemID") == cur_id:
                    self.index = i
                    break
            self._bump()

    def _track_url(self, item: dict[str, Any]) -> str:
        assert self.server
        part = item["Media"][0]["Part"][0]["key"]
        sep = "&" if "?" in part else "?"
        return f"{self.server.base}{part}{sep}X-Plex-Token={self.server.token}"

    async def _start_current(self, offset_ms: int = 0, paused: bool = False) -> None:
        item = self.current
        if item is None:
            await self._stop()
            return
        self.state = "paused" if paused else "playing"
        if not paused:
            self.output.claim(AudioEngine.SOURCE)
        self.engine.volume = self.volume / 100
        self._gen = self.engine.play(self._track_url(item), offset_ms, paused=paused)
        log.info("playing %s - %s", item.get("grandparentTitle") or item.get("originalTitle"), item.get("title"))
        self._bump()

    async def _stop(self) -> None:
        self.engine.stop()
        self.state = "stopped"
        self._bump()

    def _lost_threadsafe(self, new_owner: str) -> None:
        """Another source took the speakers (last cast wins): pause, so the
        Plex controller shows it and pressing play there takes them back."""
        if self.loop:
            self.loop.call_soon_threadsafe(lambda: self.loop.create_task(self._lost(new_owner)))  # type: ignore[union-attr]

    async def _lost(self, new_owner: str) -> None:
        if self.state == "playing" and not self.output.owns(AudioEngine.SOURCE):
            log.info("%s took over the speakers; pausing Plex", new_owner)
            self.engine.pause(True)
            self.state = "paused"
            self._bump()

    def _ended_threadsafe(self, gen: int, failed: bool) -> None:
        if self.loop:
            self.loop.call_soon_threadsafe(lambda: self.loop.create_task(self._ended(gen, failed)))  # type: ignore[union-attr]

    async def _ended(self, gen: int, failed: bool) -> None:
        if gen != self._gen or self.state not in ("playing", "paused"):
            return
        self._fail_streak = self._fail_streak + 1 if failed else 0
        if self._fail_streak >= 3:
            log.warning("3 tracks in a row failed to play; stopping")
            await self._stop()
            return
        await self._advance(+1, natural=True)

    async def _advance(self, step: int, natural: bool = False) -> None:
        async with self._lock:
            if not self.queue:
                return
            if natural and self.repeat == 1:
                await self._start_current(0)
                return
            nxt = self.index + step
            if nxt >= len(self.queue) and self.pq_id:
                # The loaded window may not be the whole queue.
                cur = self.current
                with contextlib.suppress(Exception):
                    await self._load_queue(center=cur.get("playQueueItemID") if cur else None)
                    ids = [it.get("playQueueItemID") for it in self.queue]
                    if cur and cur.get("playQueueItemID") in ids:
                        nxt = ids.index(cur.get("playQueueItemID")) + step
            if nxt >= len(self.queue):
                if self.repeat == 2:
                    nxt = 0
                else:
                    self.index = len(self.queue) - 1
                    await self._stop()
                    return
            self.index = max(0, nxt)
            await self._start_current(0)

    async def command(self, vp: "VirtualPlayer | None", action: str, q: dict[str, str]) -> None:
        if vp is not None and action != "playMedia" and self.controller_vp is None:
            self.controller_vp = vp
        if action == "playMedia":
            assert vp
            await self.play_media(vp, q)
        elif action == "play":
            if self.state == "paused":
                self.output.claim(AudioEngine.SOURCE)
                self.engine.pause(False)
                self.state = "playing"
                self._bump()
            elif self.state == "stopped" and self.current:
                await self._start_current(0)
        elif action == "pause":
            if self.state == "playing":
                self.engine.pause(True)
                self.state = "paused"
                self._bump()
        elif action == "stop":
            await self._stop()
        elif action == "skipNext":
            await self._advance(+1)
        elif action == "skipPrevious":
            if self.engine.position_ms() > 5000 or self.index == 0:
                await self._start_current(0)
            else:
                await self._advance(-1)
        elif action == "skipTo":
            target = q.get("playQueueItemID") or q.get("key", "")
            for i, it in enumerate(self.queue):
                if str(it.get("playQueueItemID")) == target or it.get("key") == target:
                    self.index = i
                    await self._start_current(0)
                    break
        elif action == "seekTo":
            if self.current:
                await self._start_current(int(float(q.get("offset", "0"))), paused=self.state == "paused")
        elif action in ("stepForward", "stepBack"):
            if self.current:
                delta = 30000 if action == "stepForward" else -15000
                await self._start_current(max(0, self.engine.position_ms() + delta))
        elif action == "setParameters":
            if "volume" in q:
                self.volume = max(0, min(100, int(float(q["volume"]))))
                self.engine.volume = self.volume / 100
            if "shuffle" in q:
                self.shuffle = int(q["shuffle"])
            if "repeat" in q:
                self.repeat = int(q["repeat"])
            self._bump()
        elif action == "refreshPlayQueue":
            await self.refresh_queue()
        else:
            raise ValueError(f"unsupported action {action}")

    # ---- timeline

    def timeline_xml(self, vp: "VirtualPlayer", command_id: str, include_metadata: bool = True) -> str:
        item = self.current
        st = self.state if item else "stopped"
        a: dict[str, Any] = {"type": "music", "itemType": "music", "state": st, "controllable": CONTROLLABLE}
        track = ""
        if item and st != "stopped" and self.server:
            dur = int(item.get("duration") or 0)
            pos = self.engine.position_ms()
            a.update(
                time=min(pos, dur) if dur else pos,
                duration=dur,
                ratingKey=item.get("ratingKey", ""),
                key=item.get("key", ""),
                containerKey=self.container_key or item.get("key", ""),
                playQueueID=self.pq_id or "",
                playQueueItemID=item.get("playQueueItemID", ""),
                playQueueVersion=self.pq_version,
                machineIdentifier=self.server.machine_id,
                address=self.server.address,
                port=self.server.port,
                protocol=self.server.protocol,
                volume=self.volume,
                shuffle=self.shuffle,
                repeat=self.repeat,
                providerIdentifier="com.plexapp.plugins.library",
            )
            if include_metadata:
                # Full metadata incl. Media/Part/Stream, like Plexamp's own timeline.
                track = _to_xml("Track", {**item, "source": self.server.machine_id})
        else:
            a.update(time=0, volume=self.volume, shuffle=self.shuffle, repeat=self.repeat)
        tl_attrs = " ".join(f"{k}={quoteattr(str(v))}" for k, v in a.items())
        location = "fullScreenMusic" if st != "stopped" else "navigation"
        return (
            '<?xml version="1.0" encoding="UTF-8"?>'
            f'<MediaContainer size="3" commandID={quoteattr(command_id)} location="{location}" '
            f'machineIdentifier={quoteattr(vp.identifier)}>'
            f"<Timeline {tl_attrs}>{track}</Timeline>"
            '<Timeline type="video" itemType="video" state="stopped" time="0"/>'
            '<Timeline type="photo" itemType="photo" state="stopped" time="0"/>'
            "</MediaContainer>"
        )

    async def _push_all(self) -> None:
        for key, sub in list(self.subscribers.items()):
            vp = virtual_players_by_id.get(sub.client_id.split("|", 1)[0])
            if vp is None:
                continue
            try:
                await self.http.post(
                    sub.url,
                    content=self.timeline_xml(vp, sub.command_id),
                    headers={"X-Plex-Client-Identifier": vp.identifier, "Content-Type": "application/xml"},
                    timeout=3.0,
                )
                sub.last_ok = time.time()
            except httpx.HTTPError:
                if time.time() - sub.last_ok > 90:
                    self.subscribers.pop(key, None)

    async def _report_pms(self) -> None:
        """Tell the Plex server what we're playing (now playing, scrobbles, resume)."""
        item, srv = self.current, self.server
        if not item or not srv:
            return
        params = {
            "ratingKey": item.get("ratingKey", ""),
            "key": item.get("key", ""),
            "state": self.state,
            "time": self.engine.position_ms(),
            "duration": item.get("duration", 0),
            "playQueueItemID": item.get("playQueueItemID", ""),
            "X-Plex-Token": srv.token,
        }
        if self.container_key:
            params["containerKey"] = self.container_key
        with contextlib.suppress(httpx.HTTPError):
            await self.http.get(f"{srv.base}/:/timeline", params=params, headers=self._pms_headers(), timeout=5.0)

    async def run(self) -> None:
        self.loop = asyncio.get_running_loop()
        while True:
            await asyncio.sleep(5)
            if self.state == "playing":
                await self._push_all()
                await self._report_pms()
            elif self.subscribers:
                await self._push_all()

    # ---- for the admin UI

    def now_playing(self) -> dict[str, Any]:
        item = self.current
        out: dict[str, Any] = {"state": self.state if item else "stopped", "volume": self.volume}
        if item and self.state != "stopped":
            out.update(
                time_ms=self.engine.position_ms(),
                duration_ms=item.get("duration"),
                title=item.get("title"),
                artist=item.get("originalTitle") or item.get("grandparentTitle"),
                album=item.get("parentTitle"),
                year=item.get("parentYear"),
                cast_by=self.controller_vp.user_title if self.controller_vp else None,
            )
            thumb = item.get("thumb") or item.get("parentThumb")
            if thumb and self.server:
                out["art"] = (
                    f"{self.server.base}/photo/:/transcode?width=300&height=300&url={thumb}"
                    f"&X-Plex-Token={self.server.token}"
                )
        return out


def _to_xml(tag: str, obj: dict[str, Any]) -> str:
    """Plex JSON metadata -> the equivalent XML element (scalars become
    attributes, lists of objects become child elements named after the key)."""
    attrs, children = [], []
    for k, v in obj.items():
        if isinstance(v, bool):
            attrs.append(f"{k}={quoteattr('1' if v else '0')}")
        elif isinstance(v, (str, int, float)):
            attrs.append(f"{k}={quoteattr(str(v))}")
        elif isinstance(v, list):
            children.extend(_to_xml(k, c) for c in v if isinstance(c, dict))
    a = (" " + " ".join(attrs)) if attrs else ""
    return f"<{tag}{a}>{''.join(children)}</{tag}>" if children else f"<{tag}{a}/>"


# ---------------------------------------------------------------- virtual players

virtual_players_by_id: dict[str, "VirtualPlayer"] = {}


@dataclass
class VirtualPlayer:
    """What one Plex user sees: its own device id and port, same engine."""

    user_uuid: str
    user_title: str
    port: int
    identifier: str
    token: str = ""
    command_ids: dict[str, str] = field(default_factory=dict)


def player_identifier(user_uuid: str) -> str:
    return str(uuid.uuid5(uuid.NAMESPACE_URL, f"housecast-player:{user_uuid}"))


def resources_xml(vp: VirtualPlayer, name: str) -> str:
    return (
        '<?xml version="1.0" encoding="UTF-8"?><MediaContainer size="1">'
        f'<Player title={quoteattr(name)} protocol="plex" protocolVersion="1" '
        f'protocolCapabilities="{CAPABILITIES}" machineIdentifier={quoteattr(vp.identifier)} '
        f'product="{PRODUCT}" platform="Linux" platformVersion="{VERSION}" deviceClass="pc"/>'
        "</MediaContainer>"
    )


def companion_app(player: HouseCastPlayer, vp_for_port: Callable[[int], VirtualPlayer | None]):
    """Raw ASGI app for the Companion endpoints; the virtual player is picked
    by the port the request arrived on."""

    ok = '<?xml version="1.0" encoding="UTF-8"?><Response code="200" status="OK"/>'

    async def app(scope, receive, send):  # type: ignore[no-untyped-def]
        if scope["type"] != "http":
            return
        vp = vp_for_port(scope["server"][1])
        headers = {k.decode().lower(): v.decode() for k, v in scope["headers"]}
        q = {k: v[0] for k, v in parse_qs(scope.get("query_string", b"").decode()).items()}
        path = scope["path"].rstrip("/")
        status, body = 200, ok

        if scope["method"] == "OPTIONS":
            body = ""
        elif vp is None:
            status, body = 404, "no player on this port"
        else:
            client_id = headers.get("x-plex-client-identifier") or q.get("X-Plex-Client-Identifier", "")
            cmd_id = q.get("commandID", "0")
            if client_id:
                vp.command_ids[client_id] = cmd_id
            try:
                if path == "/resources":
                    body = resources_xml(vp, player.name)
                elif path == "/player/timeline/poll":
                    if q.get("wait") == "1":
                        await player.wait_change(2.0)
                    body = player.timeline_xml(vp, cmd_id, q.get("includeMetadata") == "1")
                elif path == "/player/timeline/subscribe":
                    host = scope["client"][0]
                    url = f"{q.get('protocol', 'http')}://{host}:{q.get('port', '32400')}/:/timeline"
                    player.subscribers[f"{client_id}@{host}"] = Subscriber(url, vp.identifier, cmd_id)
                    asyncio.get_running_loop().create_task(player._push_all())
                elif path == "/player/timeline/unsubscribe":
                    player.subscribers.pop(f"{client_id}@{scope['client'][0]}", None)
                elif path.startswith("/player/playback/"):
                    action = path.rsplit("/", 1)[-1]
                    log.info("%s -> %s %s", vp.user_title, action, {k: v for k, v in q.items() if k != "token"})
                    await player.command(vp, action, q)
                # anything else (/player/application/..., /player/mirror/...) -> OK
            except ValueError as e:
                status, body = 400, f'<Response code="400" status={quoteattr(str(e))}/>'
            except httpx.HTTPError as e:
                log.warning("Plex server error: %s", e)
                status, body = 502, f'<Response code="502" status={quoteattr(str(e))}/>'
            except Exception as e:
                log.exception("companion %s failed", path)
                status, body = 500, f'<Response code="500" status={quoteattr(str(e))}/>'

        if DEBUG and vp is not None:
            safe_q = {k: v for k, v in q.items() if "token" not in k.lower()}
            hdrs = {k: v for k, v in headers.items() if k.startswith("x-plex") and "token" not in k}
            log.info("COMPANION %s %s %s q=%s hdr=%s -> %d %s", scope["client"][0], scope["method"], path,
                     safe_q, hdrs, status, body[:700])
        out = body.encode()
        rh = [
            (b"content-type", b"text/xml; charset=utf-8"),
            (b"content-length", str(len(out)).encode()),
            (b"access-control-allow-origin", b"*"),
            (b"access-control-allow-headers", b"*"),
            (b"access-control-allow-methods", b"GET, POST, PUT, OPTIONS"),
            (b"access-control-expose-headers", b"X-Plex-Client-Identifier"),
            (b"x-plex-client-identifier", (vp.identifier if vp else "").encode()),
        ]
        await send({"type": "http.response.start", "status": status, "headers": rh})
        await send({"type": "http.response.body", "body": out})

    return app


# ---------------------------------------------------------------- plex.tv registration


class Registrar:
    """Registers a virtual player with plex.tv under every Plex Home user.

    Uses the Home admin's token to get each member's token (the same thing
    "Switch Home User" does). Members protected by a PIN need it in HC_PLEX_PINS."""

    def __init__(
        self,
        admin_token: str,
        advertise_host: str,
        ports: list[int],
        name: str,
        kv_get: Callable[[str, Any], Any],
        kv_set: Callable[[str, Any], None],
        only_users: set[str] | None = None,
        pins: dict[str, str] | None = None,
    ):
        self.admin_token = admin_token
        self.host = advertise_host
        self.ports = ports
        self.name = name
        self.kv_get, self.kv_set = kv_get, kv_set
        self.only_users = {u.lower() for u in only_users} if only_users else None
        self.pins = {k.lower(): v for k, v in (pins or {}).items()}
        self.by_port: dict[int, VirtualPlayer] = {}
        self.status: dict[str, str] = {}
        self.http = httpx.AsyncClient(timeout=15.0)

    def _hdr(self, token: str, ident: str) -> dict[str, str]:
        return {
            "X-Plex-Token": token,
            "X-Plex-Client-Identifier": ident,
            "X-Plex-Product": PRODUCT,
            "X-Plex-Version": VERSION,
            "X-Plex-Platform": "Linux",
            "X-Plex-Platform-Version": VERSION,
            "X-Plex-Device": "Linux",
            "X-Plex-Device-Name": self.name,
            "X-Plex-Provides": "client,player,pubsub-player",
            "Accept": "application/json",
        }

    def vp_for_port(self, port: int) -> VirtualPlayer | None:
        return self.by_port.get(port)

    async def register_all(self) -> None:
        r = await self.http.get("https://plex.tv/api/v2/home/users", headers=self._hdr(self.admin_token, "housecast-registrar"))
        r.raise_for_status()
        users = r.json().get("users", [])
        port_map: dict[str, int] = dict(self.kv_get("player_ports", {}))
        for u in users:
            uid, title = u["uuid"], u.get("title") or u.get("username") or u["uuid"]
            if self.only_users and title.lower() not in self.only_users:
                continue
            if uid not in port_map:
                free = [p for p in self.ports if p not in port_map.values()]
                if not free:
                    self.status[title] = "no free port (raise HC_PLAYER_PORTS)"
                    continue
                port_map[uid] = free[0]
                self.kv_set("player_ports", port_map)
            ident = player_identifier(uid)
            try:
                if u.get("admin"):
                    token = self.admin_token
                else:
                    params = {}
                    pin = self.pins.get(title.lower())
                    if u.get("protected"):
                        if not pin:
                            self.status[title] = "PIN protected: add it to HC_PLEX_PINS"
                            continue
                        params["pin"] = pin
                    sr = await self.http.post(
                        f"https://plex.tv/api/v2/home/users/{uid}/switch",
                        params=params,
                        headers=self._hdr(self.admin_token, ident),
                    )
                    sr.raise_for_status()
                    token = sr.json()["authToken"]
                port = port_map[uid]
                vp = self.by_port.get(port)
                if vp is None or vp.user_uuid != uid:
                    vp = VirtualPlayer(uid, title, port, ident)
                    self.by_port[port] = vp
                    virtual_players_by_id[ident] = vp
                vp.token = token
                rr = await self.http.put(
                    f"https://plex.tv/devices/{ident}",
                    params={"Connection[][uri]": f"http://{self.host}:{port}", "X-Plex-Device-Name": self.name},
                    headers=self._hdr(token, ident),
                )
                rr.raise_for_status()
                self.status[title] = f"registered on :{port}"
            except (httpx.HTTPError, KeyError, ValueError) as e:
                self.status[title] = f"failed: {e}"
                log.warning("registering player for %s failed: %s", title, e)
        log.info("player registration: %s", self.status)

    async def run(self) -> None:
        while True:
            try:
                await self.register_all()
            except Exception as e:
                log.warning("plex.tv registration failed: %s", e)
                await asyncio.sleep(60)
                continue
            await asyncio.sleep(3600)

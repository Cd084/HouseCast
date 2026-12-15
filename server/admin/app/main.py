"""HouseCast admin server.

- Web UI to approve, name, group, and tune nodes, with now-playing and transport controls.
- Node API: Android nodes register, heartbeat (status in, commands out), and
  report Bluetooth/aux latency calibrations.
- Keeps snapserver in line with our DB: unapproved clients stay muted, names
  match, and each node's latency follows its current output route.
"""
from __future__ import annotations

import asyncio
import contextlib
import json
import logging
import os
import secrets
import socket
import time
from pathlib import Path
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException, Request
from fastapi.responses import FileResponse
from fastapi.security import HTTPBasic, HTTPBasicCredentials
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

from .charger import Charger
from .db import NodeDB
from .output import Output
from .plexplayer import HouseCastPlayer, Registrar, companion_app
from .snapcast import SnapcastClient, SnapcastError
from .spotify import SpotifyReceiver
from .updates import ServerRedeployer, Updater

logging.basicConfig(level=os.environ.get("HC_LOG_LEVEL", "INFO"), format="%(asctime)s %(name)s %(levelname)s %(message)s")
log = logging.getLogger("housecast")

# ---------------------------------------------------------------- config

SNAP_HOST = os.environ.get("HC_SNAPSERVER_HOST", "snapserver")
SNAP_CONTROL_PORT = int(os.environ.get("HC_SNAPSERVER_CONTROL_PORT", "1705"))
# What nodes connect to for audio. Must be reachable from the phones.
SNAP_PUBLIC_HOST = os.environ.get("HC_SNAPSERVER_PUBLIC_HOST", SNAP_HOST)
SNAP_STREAM_PORT = int(os.environ.get("HC_SNAPSERVER_STREAM_PORT", "1704"))
# Zones play this Snapcast stream unless pinned to another one in the UI.
DEFAULT_STREAM = os.environ.get("HC_DEFAULT_STREAM", "HouseCast")
# The built-in Plex player: shows up as a cast target for every Plex Home user.
PLAYER_NAME = os.environ.get("HC_PLAYER_NAME", "HouseCast")
PLAYER_FIFO = os.environ.get("HC_PLAYER_FIFO", "/snapfifo/housecast")
PLEX_TOKEN = os.environ.get("HC_PLEX_TOKEN", "")  # Plex Home admin's token
PLEX_USERS = {u.strip() for u in os.environ.get("HC_PLEX_USERS", "").split(",") if u.strip()} or None
PLEX_PINS = dict(
    p.strip().split("=", 1) for p in os.environ.get("HC_PLEX_PINS", "").split(",") if "=" in p
)
PLAYER_BASE_PORT = int(os.environ.get("HC_PLAYER_BASE_PORT", "32500"))
PLAYER_PORTS = list(range(PLAYER_BASE_PORT, PLAYER_BASE_PORT + int(os.environ.get("HC_PLAYER_PORTS", "8"))))
# Spotify Connect receiver (librespot): HouseCast also shows up in Spotify apps.
SPOTIFY = os.environ.get("HC_SPOTIFY", "true").lower() in ("1", "true", "yes")
SPOTIFY_NAME = os.environ.get("HC_SPOTIFY_NAME", "") or PLAYER_NAME
SPOTIFY_BITRATE = int(os.environ.get("HC_SPOTIFY_BITRATE", "320"))
SPOTIFY_VOLUME = int(os.environ.get("HC_SPOTIFY_VOLUME", "100"))
SPOTIFY_ZEROCONF_PORT = int(os.environ.get("HC_SPOTIFY_ZEROCONF_PORT", "0") or 0)
SPOTIFY_EVENT_PORT = int(os.environ.get("HC_SPOTIFY_EVENT_PORT", "5099"))
# Battery care: Home Assistant smart plugs keep node phones between LOW and HIGH %.
HA_URL = os.environ.get("HC_HA_URL", "")
HA_TOKEN = os.environ.get("HC_HA_TOKEN", "")
CHARGE_LOW = int(os.environ.get("HC_CHARGE_LOW", "40"))
CHARGE_HIGH = int(os.environ.get("HC_CHARGE_HIGH", "80"))
DATA_DIR = Path(os.environ.get("HC_DATA", "/data"))
ADMIN_USER = os.environ.get("HC_ADMIN_USER", "admin")
ADMIN_PASSWORD = os.environ.get("HC_ADMIN_PASSWORD", "")
NODE_TOKEN = os.environ.get("HC_NODE_TOKEN", "")
AUTO_APPROVE = os.environ.get("HC_AUTO_APPROVE", "false").lower() in ("1", "true", "yes")
ADVERTISE_HOST = os.environ.get("HC_ADVERTISE_HOST", "")
PORT = int(os.environ.get("HC_PORT", "8080"))
HEARTBEAT_SEC = 10
OFFLINE_AFTER_SEC = 45

UPDATE_REPO = os.environ.get("HC_UPDATE_REPO", "Cd084/HouseCast")
SERVER_VERSION = os.environ.get("HC_VERSION", "dev")[:12]
REDEPLOY_WEBHOOK = os.environ.get("HC_REDEPLOY_WEBHOOK", "")
DATA_DIR.mkdir(parents=True, exist_ok=True)
db = NodeDB(str(DATA_DIR / "housecast.db"))
snap = SnapcastClient(SNAP_HOST, SNAP_CONTROL_PORT)
# One FIFO, one owner at a time: whoever cast last (Plex or Spotify) wins.
output = Output(PLAYER_FIFO)
player = HouseCastPlayer(output, PLAYER_NAME)
spotify = (
    SpotifyReceiver(
        output, SPOTIFY_NAME, DATA_DIR / "spotify", SPOTIFY_EVENT_PORT,
        bitrate=SPOTIFY_BITRATE, initial_volume=SPOTIFY_VOLUME, zeroconf_port=SPOTIFY_ZEROCONF_PORT,
    )
    if SPOTIFY else None
)
registrar = Registrar(
    PLEX_TOKEN, ADVERTISE_HOST or SNAP_PUBLIC_HOST, PLAYER_PORTS, PLAYER_NAME,
    db.kv_get, db.kv_set, PLEX_USERS, PLEX_PINS,
)

# APKs for the phones: downloaded from GitHub Releases by the updater (or copied in by hand).
DOWNLOADS = DATA_DIR / "downloads"
updater = Updater(UPDATE_REPO, DOWNLOADS, db.kv_get, db.kv_set)
redeployer = ServerRedeployer(UPDATE_REPO, REDEPLOY_WEBHOOK, SERVER_VERSION)
charger = Charger(HA_URL, HA_TOKEN, CHARGE_LOW, CHARGE_HIGH, db.all, db.kv_get, db.kv_set)

# node id -> pending commands, delivered on the next heartbeat
commands: dict[str, list[dict[str, Any]]] = {}

# ---------------------------------------------------------------- auth

basic = HTTPBasic(auto_error=False)


def require_admin(creds: HTTPBasicCredentials | None = Depends(basic)) -> None:
    if not ADMIN_PASSWORD:
        return
    ok = creds is not None and secrets.compare_digest(creds.username, ADMIN_USER) and secrets.compare_digest(
        creds.password, ADMIN_PASSWORD
    )
    if not ok:
        raise HTTPException(401, "auth required", headers={"WWW-Authenticate": 'Basic realm="HouseCast"'})


def require_node(x_housecast_token: str = Header(default="")) -> None:
    if NODE_TOKEN and not secrets.compare_digest(x_housecast_token, NODE_TOKEN):
        raise HTTPException(403, "bad node token")


# ---------------------------------------------------------------- reconciliation


async def reconcile() -> None:
    """Make snapserver match our DB. Runs on every snapserver change and heartbeat."""
    if not snap.connected:
        return
    stream_ids = {st["id"] for st in snap.streams()}
    if DEFAULT_STREAM in stream_ids:
        pinned = set(db.kv_get("pinned_groups", []))
        for g in snap.groups():
            if g.get("stream_id") != DEFAULT_STREAM and g["id"] not in pinned:
                log.info("zone %s -> stream %s", g["id"], DEFAULT_STREAM)
                try:
                    await snap.mutate("Group.SetStream", {"id": g["id"], "stream_id": DEFAULT_STREAM})
                except SnapcastError as e:
                    log.warning("set stream failed: %s", e)
    nodes = {n["id"]: n for n in db.all()}
    for cid, c in snap.clients().items():
        if not c.get("connected"):
            continue
        node = nodes.get(cid)
        vol = c["config"]["volume"]
        approved = node["approved"] if node else AUTO_APPROVE
        try:
            if not approved and not vol["muted"]:
                log.info("muting unapproved client %s", cid)
                await snap.mutate("Client.SetVolume", {"id": cid, "volume": {"muted": True, "percent": vol["percent"]}})
            if node is None:
                continue
            if c["config"].get("name") != node["name"]:
                await snap.mutate("Client.SetName", {"id": cid, "name": node["name"]})
            route = node["status"].get("route")
            if route:
                want = int(node["latency"].get(route, 0))
                if c["config"].get("latency", 0) != want:
                    log.info("latency %s on %s -> %d ms", node["name"], route, want)
                    await snap.mutate("Client.SetLatency", {"id": cid, "latency": want})
        except SnapcastError as e:
            log.warning("reconcile %s failed: %s", cid, e)


snap.on_change(reconcile)


# ---------------------------------------------------------------- app

app = FastAPI(title="HouseCast")
STATIC = Path(__file__).parent / "static"


@app.on_event("startup")
async def startup() -> None:
    asyncio.create_task(snap.run())
    asyncio.create_task(player.run())
    if spotify:
        asyncio.create_task(spotify.run())
    asyncio.create_task(charger.run())
    if UPDATE_REPO:
        asyncio.create_task(updater.run())
    if UPDATE_REPO and REDEPLOY_WEBHOOK:
        asyncio.create_task(redeployer.run())
    if PLEX_TOKEN:
        asyncio.create_task(registrar.run())
    else:
        log.warning("HC_PLEX_TOKEN not set: the HouseCast player won't be offered to anyone in Plex")
    if ADVERTISE_HOST:
        asyncio.create_task(advertise())


async def advertise() -> None:
    """Announce _housecast._tcp so nodes can find the admin without typing a URL."""
    try:
        from zeroconf import ServiceInfo
        from zeroconf.asyncio import AsyncZeroconf
    except ImportError:
        log.warning("zeroconf not installed; nodes must be pointed at the admin URL by hand")
        return
    info = ServiceInfo(
        "_housecast._tcp.local.",
        "HouseCast._housecast._tcp.local.",
        addresses=[socket.inet_aton(ADVERTISE_HOST)],
        port=PORT,
        properties={"path": "/"},
        server="housecast.local.",
    )
    zc = AsyncZeroconf(interfaces=[ADVERTISE_HOST])
    await zc.async_register_service(info)
    log.info("advertising _housecast._tcp on %s:%d", ADVERTISE_HOST, PORT)


@app.get("/", dependencies=[Depends(require_admin)])
async def index():
    """index.html with the server version on its script/style URLs, so
    browsers fetch the new ones after an update instead of a cached copy."""
    from fastapi.responses import HTMLResponse
    html = (STATIC / "index.html").read_text(encoding="utf-8")
    for asset in ("/static/app.js", "/static/style.css"):
        html = html.replace(f'"{asset}"', f'"{asset}?v={SERVER_VERSION}"')
    return HTMLResponse(html, headers={"Cache-Control": "no-cache"})


app.mount("/static", StaticFiles(directory=STATIC), name="static")

# APKs for the phones. No auth: a phone being set up has no admin password,
# and APKs aren't secret.


@app.get("/favicon.ico", include_in_schema=False)
async def favicon() -> FileResponse:
    return FileResponse(STATIC / "favicon.svg", media_type="image/svg+xml")


@app.get("/apk")
async def downloads_page():
    from fastapi.responses import HTMLResponse

    files = sorted(p.name for p in DOWNLOADS.glob("*.apk")) if DOWNLOADS.is_dir() else []
    lat = updater.latest
    ver = {fn: lat.get("version") for app, fn in (("node", "housecast-node.apk"), ("remote", "housecast-remote.apk"))
           if lat.get("apps", {}).get(app)}
    items = "".join(
        f'<li><a href="/download/{f}">{f}</a>{" (v" + ver[f] + ")" if ver.get(f) else ""}</li>' for f in files
    ) or "<li>No APKs yet.</li>"
    return HTMLResponse(
        '<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">'
        f"<title>HouseCast downloads</title><link rel=\"icon\" href=\"/static/favicon.svg\" type=\"image/svg+xml\"><body style='font:18px sans-serif;padding:16px'>"
        f"<h1>HouseCast</h1><ul style='line-height:2.2'>{items}</ul></body>"
    )


@app.get("/download/{name}")
async def download(name: str) -> FileResponse:
    path = DOWNLOADS / name
    if "/" in name or not name.endswith(".apk") or not path.is_file():
        raise HTTPException(404, "not found")
    return FileResponse(path, media_type="application/vnd.android.package-archive", filename=name)


# ---------------------------------------------------------------- state view


def build_state() -> dict[str, Any]:
    now = time.time()
    clients = snap.clients()
    nodes_out = []
    seen = set()
    for n in db.all():
        seen.add(n["id"])
        nodes_out.append(_node_view(n, clients.get(n["id"]), now))
    # Snapcast clients we don't know (e.g. Snapdroid, or a node that hasn't registered yet)
    for cid, c in clients.items():
        if cid not in seen:
            nodes_out.append(_node_view(None, c, now))
    streams = snap.streams()
    return {
        "snapserver": {"connected": snap.connected, "host": SNAP_PUBLIC_HOST},
        "nodes": nodes_out,
        "groups": [
            {
                "id": g["id"],
                "name": g.get("name") or "",
                "stream_id": g.get("stream_id"),
                "muted": g.get("muted", False),
                "clients": [c["id"] for c in g.get("clients", [])],
            }
            for g in snap.groups()
        ],
        "streams": [{"id": s["id"], "status": s.get("status")} for s in streams],
        "players": players_view(),
        "plex_users": registrar.status,
        "auto_approve": AUTO_APPROVE,
        "server_version": SERVER_VERSION,
        "updates": updater.status(),
        "server_updates": redeployer.status(),
        "charger": {
            "enabled": charger.enabled, "low": CHARGE_LOW, "high": CHARGE_HIGH, "error": charger.error,
            "faults": charger.faults,
        },
        "default_stream": DEFAULT_STREAM,
    }


def players_view() -> dict[str, Any]:
    plex = {
        "reachable": True, "source": "plex", "on_speakers": output.owns("plex"),
        "controls": ["skipPrevious", "playpause", "skipNext"], **player.now_playing(),
    }
    out = {PLAYER_NAME: plex}
    if spotify:
        out["Spotify"] = spotify.now_playing()
    return out


def _node_view(n: dict[str, Any] | None, c: dict[str, Any] | None, now: float) -> dict[str, Any]:
    v: dict[str, Any] = {
        "id": (n or c)["id"],  # type: ignore[index]
        "registered": n is not None,
        "name": n["name"] if n else (c["config"].get("name") or c["host"].get("name") or c["id"]),
        "approved": bool(n and n["approved"]),
        "online": bool(n and n["last_seen"] and now - n["last_seen"] < OFFLINE_AFTER_SEC),
        "last_seen": n["last_seen"] if n else None,
        "info": n["info"] if n else {},
        "status": n["status"] if n else {},
        "latency_by_route": n["latency"] if n else {},
        "snap": None,
        "charge": charger.node_view((n or c)["id"]),  # type: ignore[index]
    }
    if n:
        ver = (n["status"] or {}).get("app_version") or (n["info"] or {}).get("app")
        v["app_version"] = ver
        v["update_available"] = updater.needs_update("node", ver)
    if c:
        v["snap"] = {
            "connected": c.get("connected", False),
            "volume": c["config"]["volume"]["percent"],
            "muted": c["config"]["volume"]["muted"],
            "latency": c["config"].get("latency", 0),
            "group_id": c["group_id"],
            "ip": c.get("host", {}).get("ip"),
            "client": c.get("snapclient", {}).get("name"),
        }
    return v


@app.get("/api/state", dependencies=[Depends(require_admin)])
async def get_state() -> dict[str, Any]:
    return build_state()


# ---------------------------------------------------------------- admin actions


class NodeEdit(BaseModel):
    name: str | None = None
    approved: bool | None = None
    volume: int | None = Field(default=None, ge=0, le=100)
    muted: bool | None = None
    latency: int | None = Field(default=None, ge=-2000, le=2000)
    group_id: str | None = None
    new_group: bool = False
    charge_plug: str | None = None  # HA switch entity; "" to clear
    charge_mode: str | None = None  # "smart" (keep LOW-HIGH %) or "always" (plug stays on)


@app.post("/api/nodes/{node_id}", dependencies=[Depends(require_admin)])
async def edit_node(node_id: str, body: NodeEdit) -> dict[str, Any]:
    node = db.get(node_id)
    clients = snap.clients()
    c = clients.get(node_id)
    if node is None and body.approved:
        # Approving a plain Snapcast client (e.g. Snapdroid): adopt it.
        name = (c and (c["config"].get("name") or c["host"].get("name"))) or node_id
        node = db.upsert_registration(node_id, name, {"adopted": True}, auto_approve=True)
    if body.charge_plug is not None:
        if body.charge_plug and not body.charge_plug.startswith("switch."):
            raise HTTPException(400, "charge_plug must be a switch.* entity")
        charger.set_plug(node_id, body.charge_plug or None)
        asyncio.create_task(charger.tick())
    if body.charge_mode is not None:
        try:
            charger.set_mode(node_id, body.charge_mode)
        except ValueError:
            raise HTTPException(400, "charge_mode must be smart or always")
        asyncio.create_task(charger.tick())
    try:
        if node is not None:
            fields: dict[str, Any] = {}
            if body.name is not None and body.name.strip():
                fields["name"] = body.name.strip()
            if body.approved is not None:
                fields["approved"] = body.approved
            if body.latency is not None:
                route = node["status"].get("route", "default")
                fields["latency"] = {**node["latency"], route: body.latency}
            db.update(node_id, **fields)
        if c:
            vol = c["config"]["volume"]
            muted = vol["muted"]
            if body.approved is True:
                muted = False
            elif body.approved is False:
                muted = True
            if body.muted is not None:
                muted = body.muted
            percent = body.volume if body.volume is not None else vol["percent"]
            if (muted, percent) != (vol["muted"], vol["percent"]):
                await snap.mutate("Client.SetVolume", {"id": node_id, "volume": {"muted": muted, "percent": percent}})
            if body.latency is not None and node is None:
                await snap.mutate("Client.SetLatency", {"id": node_id, "latency": body.latency})
            if body.group_id and body.group_id != c["group_id"]:
                target = next((g for g in snap.groups() if g["id"] == body.group_id), None)
                if target is None:
                    raise HTTPException(404, "no such group")
                members = [m["id"] for m in target["clients"]] + [node_id]
                await snap.mutate("Group.SetClients", {"id": body.group_id, "clients": members})
            elif body.new_group:
                # Removing a client from its group makes snapserver put it in a new group of its own.
                current = next(g for g in snap.groups() if g["id"] == c["group_id"])
                rest = [m["id"] for m in current["clients"] if m["id"] != node_id]
                if rest:
                    await snap.mutate("Group.SetClients", {"id": current["id"], "clients": rest})
    except SnapcastError as e:
        raise HTTPException(502, f"snapserver: {e}")
    if snap.connected:
        await snap.refresh()
    return build_state()


@app.delete("/api/nodes/{node_id}", dependencies=[Depends(require_admin)])
async def delete_node(node_id: str) -> dict[str, Any]:
    db.delete(node_id)
    commands.pop(node_id, None)
    c = snap.clients().get(node_id)
    if c and not c.get("connected"):
        with contextlib.suppress(SnapcastError):
            await snap.mutate("Server.DeleteClient", {"id": node_id})
    return build_state()


class NodeCommand(BaseModel):
    cmd: str  # calibrate | identify | reconnect | bt_connect | restart


@app.post("/api/nodes/{node_id}/command", dependencies=[Depends(require_admin)])
async def queue_command(node_id: str, body: NodeCommand) -> dict[str, str]:
    if body.cmd not in {"calibrate", "identify", "reconnect", "bt_connect", "restart", "update"}:
        raise HTTPException(400, "unknown command")
    if db.get(node_id) is None:
        raise HTTPException(404, "not a HouseCast node")
    commands.setdefault(node_id, []).append({"cmd": body.cmd, "at": time.time()})
    return {"queued": body.cmd}


class GroupEdit(BaseModel):
    name: str | None = None
    stream_id: str | None = None
    muted: bool | None = None


@app.post("/api/groups/{group_id}", dependencies=[Depends(require_admin)])
async def edit_group(group_id: str, body: GroupEdit) -> dict[str, Any]:
    try:
        if body.name is not None:
            await snap.mutate("Group.SetName", {"id": group_id, "name": body.name})
        if body.stream_id is not None:
            # Choosing anything but the default pins the zone to it.
            pinned = set(db.kv_get("pinned_groups", []))
            if body.stream_id == DEFAULT_STREAM:
                pinned.discard(group_id)
            else:
                pinned.add(group_id)
            db.kv_set("pinned_groups", sorted(pinned))
            await snap.mutate("Group.SetStream", {"id": group_id, "stream_id": body.stream_id})
        if body.muted is not None:
            await snap.mutate("Group.SetMute", {"id": group_id, "mute": body.muted})
        await snap.refresh()
    except SnapcastError as e:
        raise HTTPException(502, f"snapserver: {e}")
    return build_state()


@app.get("/api/ha/switches", dependencies=[Depends(require_admin)])
async def ha_switches() -> list[dict[str, str]]:
    if not charger.enabled:
        raise HTTPException(400, "Home Assistant not configured (HC_HA_URL / HC_HA_TOKEN)")
    try:
        return await charger.switches()
    except Exception as e:
        raise HTTPException(502, f"home assistant: {e}")


@app.post("/api/players/{name}/{action}", dependencies=[Depends(require_admin)])
async def player_action(name: str, action: str) -> dict[str, str]:
    if name == "Spotify" and spotify:
        if action not in {"stop", "pause"}:
            raise HTTPException(400, f"unsupported action {action}")
        spotify.stop()
        return {"ok": action}
    if name != PLAYER_NAME:
        raise HTTPException(404, "no such player")
    if action not in {"play", "pause", "skipNext", "skipPrevious", "stop"}:
        raise HTTPException(400, f"unsupported action {action}")
    try:
        await player.command(None, action, {})
    except Exception as e:
        raise HTTPException(502, f"player: {e}")
    return {"ok": action}


# ---------------------------------------------------------------- node API


class Registration(BaseModel):
    id: str = Field(min_length=4, max_length=64)
    name: str = Field(min_length=1, max_length=64)
    info: dict[str, Any] = {}


@app.post("/api/node/register", dependencies=[Depends(require_node)])
async def node_register(reg: Registration) -> dict[str, Any]:
    node = db.upsert_registration(reg.id, reg.name, reg.info, AUTO_APPROVE)
    log.info("node registered: %s (%s) approved=%s", node["name"], reg.id, node["approved"])
    return _node_config(node)


class Heartbeat(BaseModel):
    route: str | None = None  # e.g. "speaker", "wired", "usb", "bt:AA:BB:CC:DD:EE:FF"
    route_name: str | None = None
    playing: bool | None = None
    snap_connected: bool | None = None
    sync_error_ms: float | None = None
    clock_offset_ms: float | None = None
    buffer_ms: float | None = None
    underruns: int | None = None
    battery: int | None = None
    charging: bool | None = None  # plugged into power (AC/USB/wireless)
    battery_mv: int | None = None
    battery_health: str | None = None  # good, overheat, dead, over_voltage, cold, failure, unknown
    battery_temp_c: float | None = None
    wifi_rssi: int | None = None
    app_version: str | None = None
    quiet: str | None = None  # dnd | volumes | partial: ... | off


@app.post("/api/node/{node_id}/heartbeat", dependencies=[Depends(require_node)])
async def node_heartbeat(node_id: str, hb: Heartbeat) -> dict[str, Any]:
    node = db.get(node_id)
    if node is None:
        raise HTTPException(404, "register first")
    status = {k: v for k, v in hb.model_dump().items() if v is not None}
    route_changed = status.get("route") != node["status"].get("route")
    db.update(node_id, last_seen=time.time(), status=status)
    if route_changed:
        await reconcile()
    out = _node_config(db.get(node_id))  # type: ignore[arg-type]
    out["commands"] = commands.pop(node_id, [])
    return out


class Calibration(BaseModel):
    route: str
    latency_ms: int = Field(ge=-2000, le=2000)
    samples: list[float] = []


@app.post("/api/node/{node_id}/calibration", dependencies=[Depends(require_node)])
async def node_calibration(node_id: str, cal: Calibration) -> dict[str, Any]:
    node = db.get(node_id)
    if node is None:
        raise HTTPException(404, "register first")
    db.update(node_id, latency={**node["latency"], cal.route: cal.latency_ms})
    log.info("calibration %s %s = %d ms (samples %s)", node["name"], cal.route, cal.latency_ms, cal.samples)
    await reconcile()
    return {"ok": True}


def _node_config(node: dict[str, Any]) -> dict[str, Any]:
    ver = (node["status"] or {}).get("app_version") or (node["info"] or {}).get("app")
    return {
        "update": updater.offer("node") if updater.needs_update("node", ver) else None,
        "name": node["name"],
        "approved": node["approved"],
        "snapserver": {"host": SNAP_PUBLIC_HOST, "port": SNAP_STREAM_PORT},
        "heartbeat_sec": HEARTBEAT_SEC,
        "latency_by_route": node["latency"],
    }


@app.get("/api/updates")
async def updates() -> dict[str, Any]:
    """Latest app versions this server can hand out (no auth: phones ask)."""
    return {"node": updater.offer("node"), "remote": updater.offer("remote"), "server": SERVER_VERSION}


@app.post("/api/updates/check", dependencies=[Depends(require_admin)])
async def updates_check() -> dict[str, Any]:
    try:
        await updater.check()
    except Exception as e:
        raise HTTPException(502, f"update check failed: {e}")
    return build_state()


# ---------------------------------------------------------------- backup / restore
# One JSON file: our DB (nodes, approvals, names, delay calibrations, charger
# plugs, zone pins) plus each node's Snapcast volume/mute. Restoring onto a
# fresh install brings every phone back approved and configured; the phones
# keep their node IDs, so they just reconnect.

BACKUP_FORMAT = 1
# Rebuilt automatically, and replacing them under a running server would only
# confuse it (port map is live in the Plex registrar; release info comes from GitHub).
BACKUP_SKIP_KV = {"player_ports", "latest_release"}


@app.get("/api/backup", dependencies=[Depends(require_admin)])
async def backup():
    from fastapi.responses import JSONResponse

    data = db.export()
    for k in BACKUP_SKIP_KV:
        data["kv"].pop(k, None)
    volumes = {
        cid: {"percent": c["config"]["volume"]["percent"], "muted": c["config"]["volume"]["muted"]}
        for cid, c in snap.clients().items()
    }
    body = {
        "housecast_backup": BACKUP_FORMAT,
        "created": time.time(),
        "server_version": SERVER_VERSION,
        **data,
        "snapcast": {"volumes": volumes},
    }
    stamp = time.strftime("%Y%m%d-%H%M")
    return JSONResponse(body, headers={"Content-Disposition": f'attachment; filename="housecast-backup-{stamp}.json"'})


@app.post("/api/restore", dependencies=[Depends(require_admin)])
async def restore(request: Request) -> dict[str, Any]:
    try:
        data = await request.json()
    except Exception:
        raise HTTPException(400, "not a JSON file")
    if not isinstance(data, dict) or "housecast_backup" not in data:
        raise HTTPException(400, "not a HouseCast backup file")
    if int(data["housecast_backup"]) > BACKUP_FORMAT:
        raise HTTPException(400, "backup is from a newer HouseCast; update the server first")
    # Keep a copy of what we're replacing, in case the wrong file was picked.
    prev = {"housecast_backup": BACKUP_FORMAT, "created": time.time(), "server_version": SERVER_VERSION, **db.export()}
    (DATA_DIR / "before-restore.json").write_text(json.dumps(prev, indent=1))
    try:
        n = db.restore(data, skip_kv=BACKUP_SKIP_KV)
    except ValueError as e:
        raise HTTPException(400, str(e))
    vols = (data.get("snapcast") or {}).get("volumes") or {}
    applied = 0
    if snap.connected:
        present = snap.clients()
        for cid, v in vols.items():
            if cid not in present:
                continue
            try:
                await snap.mutate(
                    "Client.SetVolume",
                    {"id": cid, "volume": {"percent": int(v.get("percent", 100)), "muted": bool(v.get("muted"))}},
                )
                applied += 1
            except SnapcastError as e:
                log.warning("restore volume %s: %s", cid, e)
        await reconcile()
    log.info("restored backup: %d nodes, %d volumes", n, applied)
    return {"nodes": n, "volumes": applied, "state": build_state()}


@app.get("/api/health")
async def health() -> dict[str, Any]:
    return {
        "ok": True, "snapserver": snap.connected, "player": player.state, "plex_users": registrar.status,
        "spotify": spotify.state if spotify else "off", "speakers": output.owner,
    }


@app.exception_handler(SnapcastError)
async def snap_error(_: Request, exc: SnapcastError):
    from fastapi.responses import JSONResponse

    return JSONResponse({"detail": f"snapserver: {exc}"}, status_code=502)


# ---------------------------------------------------------------- serving
# One process listens on the admin port and on the player ports; requests are
# routed by the port they arrived on.

_companion = companion_app(player, registrar.vp_for_port)


async def asgi(scope, receive, send):  # type: ignore[no-untyped-def]
    if scope["type"] == "http" and scope.get("server") and scope["server"][1] in PLAYER_PORTS:
        await _companion(scope, receive, send)
    else:
        await app(scope, receive, send)


def serve() -> None:
    import uvicorn

    socks = []
    for port in [PORT, *PLAYER_PORTS]:
        sk = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sk.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sk.bind(("0.0.0.0", port))
        sk.listen(128)
        socks.append(sk)
    config = uvicorn.Config(asgi, log_level="info", access_log=False, timeout_keep_alive=30)
    uvicorn.Server(config).run(sockets=socks)


if __name__ == "__main__":
    serve()

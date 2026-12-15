"""Keeps the latest Android APKs from GitHub Releases on the server.

Every few hours: read the repo's latest release (tag vX.Y.Z), download its
housecast-node.apk / housecast-remote.apk into <data>/downloads. Phones then
fetch updates from the server over the LAN (no GitHub access or rate limits
on the phones), and the admin can tell which nodes are out of date.

Version codes match the Android build: X*10000 + Y*100 + Z.
"""
from __future__ import annotations

import asyncio
import logging
import os
import time
from pathlib import Path
from typing import Any, Callable

import httpx

log = logging.getLogger("housecast.updates")

APKS = {"node": "housecast-node.apk", "remote": "housecast-remote.apk"}


def version_code(name: str | None) -> int:
    if not name:
        return 0
    parts = name.lstrip("v").split("-")[0].split(".")
    nums = [int(p) if p.isdigit() else 0 for p in parts] + [0, 0, 0]
    return nums[0] * 10000 + nums[1] * 100 + nums[2]


class Updater:
    def __init__(
        self,
        repo: str,
        downloads: Path,
        kv_get: Callable[[str, Any], Any],
        kv_set: Callable[[str, Any], None],
        interval_h: float = 6.0,
    ):
        self.repo = repo
        self.downloads = downloads
        self.kv_get, self.kv_set = kv_get, kv_set
        self.interval = interval_h * 3600
        self.checked: float | None = None
        self.error: str | None = None
        self.http = httpx.AsyncClient(
            timeout=httpx.Timeout(60.0, connect=10.0),
            follow_redirects=True,
            headers={"Accept": "application/vnd.github+json", "User-Agent": "HouseCast-server"},
        )

    @property
    def latest(self) -> dict[str, Any]:
        """{"tag": "v0.3.0", "version": "0.3.0", "code": 300, "apps": {"node": true, ...}}"""
        return self.kv_get("latest_release", {}) or {}

    def offer(self, app: str) -> dict[str, Any] | None:
        """What to tell an app about the latest version of itself (None = nothing)."""
        lat = self.latest
        if not lat or not lat.get("apps", {}).get(app):
            return None
        if not (self.downloads / APKS[app]).is_file():
            return None
        return {"version": lat["version"], "code": lat["code"], "url": f"/download/{APKS[app]}"}

    def needs_update(self, app: str, current: str | None) -> bool:
        o = self.offer(app)
        return bool(o and current and version_code(current) < o["code"])

    def status(self) -> dict[str, Any]:
        return {
            "repo": self.repo,
            "latest": self.latest.get("version"),
            "checked": self.checked,
            "error": self.error,
        }

    async def check(self) -> None:
        r = await self.http.get(f"https://api.github.com/repos/{self.repo}/releases/latest")
        if r.status_code == 404:
            self.error = "no releases yet"
            return
        r.raise_for_status()
        rel = r.json()
        tag = rel.get("tag_name", "")
        assets = {a["name"]: a["browser_download_url"] for a in rel.get("assets", [])}
        self.downloads.mkdir(parents=True, exist_ok=True)
        lat = self.latest
        apps: dict[str, bool] = {}
        for app, fname in APKS.items():
            url = assets.get(fname)
            if not url:
                continue
            dest = self.downloads / fname
            if lat.get("tag") != tag or not dest.is_file():
                tmp = dest.with_suffix(".part")
                async with self.http.stream("GET", url) as resp:
                    resp.raise_for_status()
                    with open(tmp, "wb") as f:
                        async for chunk in resp.aiter_bytes(1 << 16):
                            f.write(chunk)
                os.replace(tmp, dest)
                log.info("downloaded %s %s", fname, tag)
            apps[app] = True
        self.kv_set("latest_release", {"tag": tag, "version": tag.lstrip("v"), "code": version_code(tag), "apps": apps})
        self.error = None

    async def run(self) -> None:
        await asyncio.sleep(20)
        while True:
            try:
                await self.check()
            except Exception as e:
                self.error = str(e)
                log.warning("update check failed: %s", e)
            self.checked = time.time()
            await asyncio.sleep(self.interval)


class ServerRedeployer:
    """Redeploys this server when GitHub has newer images, via a webhook.

    Portainer's own git polling can't be relied on (and it can also redeploy
    before Actions has finished pushing the new images). Instead we ask GitHub
    for the newest *successful* server-images build on main; if its commit
    isn't the one we're running, we POST the stack's redeploy webhook
    (HC_REDEPLOY_WEBHOOK, e.g. a Portainer stack webhook), which pulls the
    new images and recreates the containers, this one included.
    """

    WORKFLOW = "server-images.yml"
    RETRY_S = 30 * 60  # don't re-fire for the same commit more often than this

    def __init__(self, repo: str, webhook: str, running: str, interval_s: float = 300.0):
        self.repo, self.webhook, self.running = repo, webhook, running
        self.interval = interval_s
        self.latest: str | None = None
        self.error: str | None = None
        self._fired: dict[str, float] = {}
        self.http = httpx.AsyncClient(
            timeout=httpx.Timeout(30.0, connect=10.0),
            headers={"Accept": "application/vnd.github+json", "User-Agent": "HouseCast-server"},
        )
        # Portainer usually has a self-signed certificate.
        self.hook = httpx.AsyncClient(timeout=httpx.Timeout(120.0, connect=10.0), verify=False)

    def status(self) -> dict[str, Any]:
        return {"enabled": bool(self.webhook), "latest_build": self.latest, "error": self.error}

    async def check(self) -> None:
        r = await self.http.get(
            f"https://api.github.com/repos/{self.repo}/actions/workflows/{self.WORKFLOW}/runs",
            # Not status=success: GitHub's filtered list can lag new runs by
            # hours (seen 2026-12-15). Filter here instead.
            params={"branch": "main", "per_page": 10},
        )
        r.raise_for_status()
        runs = [x for x in r.json().get("workflow_runs") or [] if x.get("conclusion") == "success"]
        if not runs:
            return
        sha = runs[0]["head_sha"][:12]
        self.latest = sha
        self.error = None
        if sha == self.running or self.running == "dev":
            return
        if time.time() - self._fired.get(sha, 0) < self.RETRY_S:
            return
        self._fired[sha] = time.time()
        log.info("server %s is behind build %s: redeploying", self.running, sha)
        resp = await self.hook.post(self.webhook)
        if resp.status_code >= 300:
            raise RuntimeError(f"redeploy webhook returned {resp.status_code}")

    async def run(self) -> None:
        await asyncio.sleep(60)
        while True:
            try:
                await self.check()
            except Exception as e:
                self.error = str(e)
                log.warning("server update check failed: %s", e)
            await asyncio.sleep(self.interval)

"""Battery care for always-plugged-in node phones, via Home Assistant smart plugs.

Each node can be assigned a HA switch (the plug its charger is on). Nodes
report battery % in their heartbeat; we keep them between LOW and HIGH:

  * plug OFF when every phone on it is at or above HIGH
  * plug ON  when any phone on it is at or below LOW
  * plug ON  when any phone on it is offline / not reporting (fail safe:
    a phone must never run flat because HouseCast lost track of it)
  * otherwise leave it alone (hysteresis)

Several phones may share one plug.

Per node, the mode can be "always" instead: the plug stays on. Use that for
phones whose battery can't carry them any more (a worn battery can read 60%
and still brown out and boot-loop the moment it's off the charger).

Faults (shown in the admin and sent as a Home Assistant notification, and
cleared again when they go away):
  * the plug is unavailable in HA (dead, unplugged, off the network)
  * the plug is on, yet a phone on it says it isn't plugged in (dead charger,
    cable, or plug relay)
  * a phone is on battery and at or below CRITICAL %
"""
from __future__ import annotations

import asyncio
import logging
import re
import time
from typing import Any, Callable

import httpx

log = logging.getLogger("housecast.charger")

# Entities that are switches but obviously not mains plugs.
_NOISE = ("_led", "_auto_off_enabled", "_auto_update_enabled", "_detect", "_motion", "_recordings",
          "_snapshots", "_review_alerts", "_review_detections")


class Charger:
    def __init__(
        self,
        ha_url: str,
        ha_token: str,
        low: int,
        high: int,
        nodes: Callable[[], list[dict[str, Any]]],
        kv_get: Callable[[str, Any], Any],
        kv_set: Callable[[str, Any], None],
        stale_after: float = 120.0,
        critical: int = 20,
        not_charging_grace: float = 180.0,
    ):
        self.url = ha_url.rstrip("/")
        self.enabled = bool(ha_url and ha_token)
        self.low, self.high = low, high
        self.nodes = nodes
        self.kv_get, self.kv_set = kv_get, kv_set
        self.stale_after = stale_after
        self.http = httpx.AsyncClient(timeout=10.0, headers={"Authorization": f"Bearer {ha_token}"})
        self.plug_state: dict[str, str] = {}  # entity -> on/off/unavailable
        self.last_action: dict[str, str] = {}  # entity -> human-readable
        self.error: str | None = None
        self.critical = critical
        self.grace = not_charging_grace
        self.on_since: dict[str, float] = {}  # entity -> when we first saw it on
        self.faults: dict[str, str] = {}  # entity -> message

    # ---- mapping node -> plug entity

    def plugs(self) -> dict[str, str]:
        return dict(self.kv_get("charge_plugs", {}))

    def set_plug(self, node_id: str, entity: str | None) -> None:
        m = self.plugs()
        if entity:
            m[node_id] = entity
        else:
            m.pop(node_id, None)
        self.kv_set("charge_plugs", m)

    def modes(self) -> dict[str, str]:
        return dict(self.kv_get("charge_modes", {}))

    def set_mode(self, node_id: str, mode: str) -> None:
        if mode not in ("smart", "always"):
            raise ValueError(mode)
        m = self.modes()
        if mode == "smart":
            m.pop(node_id, None)
        else:
            m[node_id] = mode
        self.kv_set("charge_modes", m)

    def node_view(self, node_id: str) -> dict[str, Any] | None:
        ent = self.plugs().get(node_id)
        if not ent:
            return None
        return {
            "plug": ent,
            "mode": self.modes().get(node_id, "smart"),
            "state": self.plug_state.get(ent),
            "last_action": self.last_action.get(ent),
            "fault": self.faults.get(ent),
        }

    # ---- HA

    async def switches(self) -> list[dict[str, str]]:
        r = await self.http.get(f"{self.url}/api/states")
        r.raise_for_status()
        out = []
        for s in r.json():
            e = s["entity_id"]
            if e.startswith("switch.") and not re.sub(r"_\d+$", "", e).endswith(_NOISE):
                out.append({"entity_id": e, "name": s["attributes"].get("friendly_name") or e, "state": s["state"]})
        return sorted(out, key=lambda x: x["name"].lower())

    async def _state(self, entity: str) -> str:
        r = await self.http.get(f"{self.url}/api/states/{entity}")
        r.raise_for_status()
        return r.json().get("state", "unknown")

    async def _notify(self, entity: str, message: str | None) -> None:
        """HA persistent notification per plug; None dismisses it."""
        nid = "housecast_" + entity.replace(".", "_")
        try:
            if message:
                await self.http.post(
                    f"{self.url}/api/services/persistent_notification/create",
                    json={"title": "HouseCast charger problem", "message": message, "notification_id": nid},
                )
            else:
                await self.http.post(
                    f"{self.url}/api/services/persistent_notification/dismiss", json={"notification_id": nid}
                )
        except httpx.HTTPError as e:
            log.warning("HA notification for %s: %s", entity, e)

    async def _turn(self, entity: str, on: bool) -> None:
        r = await self.http.post(
            f"{self.url}/api/services/switch/{'turn_on' if on else 'turn_off'}", json={"entity_id": entity}
        )
        r.raise_for_status()

    # ---- control loop

    def decide(self, members: list[dict[str, Any]], now: float) -> tuple[bool | None, str]:
        """True = on, False = off, None = leave as is; plus the reason."""
        modes = self.modes()
        always = [n["name"] for n in members if modes.get(n["id"]) == "always"]
        if always:
            return True, "always on: " + ", ".join(always)
        levels = []
        for n in members:
            st = n.get("status") or {}
            fresh = n.get("last_seen") and now - n["last_seen"] < self.stale_after
            if not fresh or st.get("battery") is None:
                return True, f"{n['name']} not reporting"
            levels.append((n["name"], int(st["battery"])))
        low = [f"{name} {b}%" for name, b in levels if b <= self.low]
        if low:
            return True, "low: " + ", ".join(low)
        if all(b >= self.high for _, b in levels):
            return False, "full: " + ", ".join(f"{name} {b}%" for name, b in levels)
        return None, ""

    async def tick(self) -> None:
        mapping = self.plugs()
        if not mapping:
            return
        by_id = {n["id"]: n for n in self.nodes()}
        groups: dict[str, list[dict[str, Any]]] = {}
        for node_id, ent in mapping.items():
            if node_id in by_id:
                groups.setdefault(ent, []).append(by_id[node_id])
        now = time.time()
        for ent, members in groups.items():
            try:
                cur = await self._state(ent)
                self.plug_state[ent] = cur
                want, why = self.decide(members, now)
                if want is not None and cur in ("on", "off") and (cur == "on") != want:
                    await self._turn(ent, want)
                    cur = self.plug_state[ent] = "on" if want else "off"
                    msg = f"{time.strftime('%H:%M')} turned {'on' if want else 'off'} ({why})"
                    self.last_action[ent] = msg
                    log.info("charger %s %s", ent, msg)
            except httpx.HTTPError as e:
                cur = self.plug_state[ent] = "error"
                log.warning("charger %s: %s", ent, e)
            if cur == "on":
                self.on_since.setdefault(ent, now)
            else:
                self.on_since.pop(ent, None)
            await self._set_fault(ent, self.fault(ent, cur, members, now))
        # Plugs nobody uses any more: drop their faults.
        for ent in list(self.faults):
            if ent not in groups:
                await self._set_fault(ent, None)

    def fault(self, ent: str, cur: str, members: list[dict[str, Any]], now: float) -> str | None:
        names = ", ".join(n["name"] for n in members)
        if cur in ("unavailable", "unknown", "error"):
            return f"Plug {ent} is {cur} in Home Assistant, so {names} can't charge."
        problems = []
        for n in members:
            st = n.get("status") or {}
            fresh = n.get("last_seen") and now - n["last_seen"] < self.stale_after
            if not fresh:
                continue
            on_battery = st.get("charging") is False
            if cur == "on" and on_battery and now - self.on_since.get(ent, now) >= self.grace:
                problems.append(f"{n['name']} is not charging although {ent} is on. Check the plug, charger and cable.")
            elif on_battery and st.get("battery") is not None and int(st["battery"]) <= self.critical:
                problems.append(f"{n['name']} is at {st['battery']}% on battery.")
        return " ".join(problems) or None

    async def _set_fault(self, ent: str, msg: str | None) -> None:
        old = self.faults.get(ent)
        if msg:
            self.faults[ent] = msg
            if msg != old:
                log.warning("charger fault %s: %s", ent, msg)
                await self._notify(ent, msg)
        elif old:
            del self.faults[ent]
            log.info("charger fault cleared %s", ent)
            await self._notify(ent, None)

    async def run(self) -> None:
        if not self.enabled:
            return
        while True:
            try:
                await self.tick()
                self.error = None
            except Exception as e:
                self.error = str(e)
                log.exception("charger tick failed")
            await asyncio.sleep(30)

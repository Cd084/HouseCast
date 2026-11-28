"""Async JSON-RPC client for snapserver's TCP control port (1705).

Messages are newline-delimited JSON. Replies carry the request id;
notifications (Client.OnConnect, Group.OnStreamChanged, ...) don't. Instead of
patching state from every notification type, we re-fetch Server.GetStatus
(cheap: a few KB) whenever anything changes.
"""
from __future__ import annotations

import asyncio
import itertools
import json
import logging
from typing import Any, Awaitable, Callable

log = logging.getLogger("housecast.snapcast")


class SnapcastError(RuntimeError):
    pass


class SnapcastClient:
    def __init__(self, host: str, port: int = 1705):
        self.host = host
        self.port = port
        self.status: dict[str, Any] | None = None
        self.connected = False
        self._writer: asyncio.StreamWriter | None = None
        self._ids = itertools.count(1)
        self._pending: dict[int, asyncio.Future] = {}
        self._on_change: list[Callable[[], Awaitable[None]]] = []
        self._refresh_scheduled = False

    def on_change(self, cb: Callable[[], Awaitable[None]]) -> None:
        self._on_change.append(cb)

    async def run(self) -> None:
        """Connect forever, reconnecting with backoff."""
        delay = 1.0
        while True:
            try:
                reader, writer = await asyncio.open_connection(self.host, self.port)
                self._writer = writer
                self.connected = True
                delay = 1.0
                log.info("connected to snapserver %s:%s", self.host, self.port)
                refresh = asyncio.create_task(self.refresh())
                await self._read_loop(reader)
                refresh.cancel()
            except (OSError, asyncio.IncompleteReadError) as e:
                log.warning("snapserver connection failed: %s", e)
            finally:
                self.connected = False
                self._writer = None
                for fut in self._pending.values():
                    if not fut.done():
                        fut.set_exception(SnapcastError("disconnected"))
                self._pending.clear()
            await asyncio.sleep(delay)
            delay = min(delay * 2, 15.0)

    async def _read_loop(self, reader: asyncio.StreamReader) -> None:
        while True:
            line = await reader.readline()
            if not line:
                return
            try:
                msg = json.loads(line)
            except json.JSONDecodeError:
                log.warning("bad JSON from snapserver: %r", line[:200])
                continue
            # Batch replies arrive as lists; we never send batches, but be safe.
            for m in msg if isinstance(msg, list) else [msg]:
                self._handle(m)

    def _handle(self, msg: dict[str, Any]) -> None:
        if "id" in msg and msg["id"] in self._pending:
            fut = self._pending.pop(msg["id"])
            if fut.done():
                return
            if "error" in msg:
                fut.set_exception(SnapcastError(str(msg["error"])))
            else:
                fut.set_result(msg.get("result"))
        elif "method" in msg:
            # Any notification: state changed somewhere. Coalesce bursts.
            self._schedule_refresh()

    def _schedule_refresh(self) -> None:
        if self._refresh_scheduled:
            return
        self._refresh_scheduled = True

        async def later():
            await asyncio.sleep(0.2)
            self._refresh_scheduled = False
            try:
                await self.refresh()
            except SnapcastError as e:
                log.warning("refresh failed: %s", e)

        asyncio.create_task(later())

    async def call(self, method: str, params: dict[str, Any] | None = None, timeout: float = 5.0) -> Any:
        if not self._writer:
            raise SnapcastError("not connected to snapserver")
        req_id = next(self._ids)
        req: dict[str, Any] = {"id": req_id, "jsonrpc": "2.0", "method": method}
        if params is not None:
            req["params"] = params
        fut = asyncio.get_running_loop().create_future()
        self._pending[req_id] = fut
        self._writer.write((json.dumps(req) + "\r\n").encode())
        await self._writer.drain()
        try:
            return await asyncio.wait_for(fut, timeout)
        finally:
            self._pending.pop(req_id, None)

    async def refresh(self) -> None:
        result = await self.call("Server.GetStatus")
        self.status = result["server"]
        for cb in self._on_change:
            try:
                await cb()
            except Exception:  # a broken listener must not kill the client
                log.exception("on_change callback failed")

    async def mutate(self, method: str, params: dict[str, Any]) -> Any:
        """Call a state-changing method, then refresh our cached status."""
        result = await self.call(method, params)
        self._schedule_refresh()
        return result

    # ---- convenience views over the cached status ----

    def clients(self) -> dict[str, dict[str, Any]]:
        """client id -> client dict, with 'group_id' added."""
        out: dict[str, dict[str, Any]] = {}
        if not self.status:
            return out
        for g in self.status.get("groups", []):
            for c in g.get("clients", []):
                out[c["id"]] = {**c, "group_id": g["id"]}
        return out

    def groups(self) -> list[dict[str, Any]]:
        return list(self.status.get("groups", [])) if self.status else []

    def streams(self) -> list[dict[str, Any]]:
        return list(self.status.get("streams", [])) if self.status else []

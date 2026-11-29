"""Tiny SQLite store for HouseCast node registrations.

Snapcast owns the live audio state (volume, mute, latency, groups). We only
keep what Snapcast doesn't know: approval, the node's friendly name, device
info, and the per-output latency calibrations (a phone on aux vs. on the
Dewalt radio over Bluetooth needs different offsets).
"""
from __future__ import annotations

import json
import sqlite3
import threading
import time
from typing import Any

SCHEMA = """
CREATE TABLE IF NOT EXISTS nodes (
    id          TEXT PRIMARY KEY,
    name        TEXT NOT NULL,
    approved    INTEGER NOT NULL DEFAULT 0,
    created     REAL NOT NULL,
    last_seen   REAL,
    info        TEXT NOT NULL DEFAULT '{}',
    status      TEXT NOT NULL DEFAULT '{}',
    latency     TEXT NOT NULL DEFAULT '{}'   -- route key -> ms
);
CREATE TABLE IF NOT EXISTS kv (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
"""


class NodeDB:
    def __init__(self, path: str):
        self._conn = sqlite3.connect(path, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._lock = threading.Lock()
        with self._lock:
            self._conn.executescript(SCHEMA)
            self._conn.commit()

    def _row(self, r: sqlite3.Row | None) -> dict[str, Any] | None:
        if r is None:
            return None
        d = dict(r)
        d["approved"] = bool(d["approved"])
        for k in ("info", "status", "latency"):
            d[k] = json.loads(d[k] or "{}")
        return d

    def get(self, node_id: str) -> dict[str, Any] | None:
        with self._lock:
            return self._row(self._conn.execute("SELECT * FROM nodes WHERE id=?", (node_id,)).fetchone())

    def all(self) -> list[dict[str, Any]]:
        with self._lock:
            rows = self._conn.execute("SELECT * FROM nodes ORDER BY name").fetchall()
        return [self._row(r) for r in rows]  # type: ignore[misc]

    def upsert_registration(self, node_id: str, name: str, info: dict[str, Any], auto_approve: bool) -> dict[str, Any]:
        now = time.time()
        # Remember the name the phone itself reported, so we can tell "renamed
        # on the phone" (new reported name -> it wins) from "phone restarted"
        # (same reported name -> keep a name set in the admin). Last rename wins.
        info = {**info, "reported_name": name}
        with self._lock:
            existing = self._conn.execute("SELECT info FROM nodes WHERE id=?", (node_id,)).fetchone()
            if existing:
                old = json.loads(existing[0] or "{}")
                if old.get("reported_name") != name:
                    self._conn.execute(
                        "UPDATE nodes SET name=?, info=?, last_seen=? WHERE id=?", (name, json.dumps(info), now, node_id)
                    )
                else:
                    self._conn.execute(
                        "UPDATE nodes SET info=?, last_seen=? WHERE id=?", (json.dumps(info), now, node_id)
                    )
            else:
                self._conn.execute(
                    "INSERT INTO nodes (id, name, approved, created, last_seen, info) VALUES (?,?,?,?,?,?)",
                    (node_id, name, int(auto_approve), now, now, json.dumps(info)),
                )
            self._conn.commit()
        return self.get(node_id)  # type: ignore[return-value]

    def update(self, node_id: str, **fields: Any) -> None:
        if not fields:
            return
        cols, vals = [], []
        for k, v in fields.items():
            if k not in {"name", "approved", "last_seen", "info", "status", "latency"}:
                raise ValueError(k)
            cols.append(f"{k}=?")
            vals.append(json.dumps(v) if k in ("info", "status", "latency") else (int(v) if k == "approved" else v))
        with self._lock:
            self._conn.execute(f"UPDATE nodes SET {', '.join(cols)} WHERE id=?", (*vals, node_id))
            self._conn.commit()

    def kv_get(self, key: str, default: Any = None) -> Any:
        with self._lock:
            r = self._conn.execute("SELECT value FROM kv WHERE key=?", (key,)).fetchone()
        return json.loads(r[0]) if r else default

    def kv_set(self, key: str, value: Any) -> None:
        with self._lock:
            self._conn.execute(
                "INSERT INTO kv (key, value) VALUES (?, ?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                (key, json.dumps(value)),
            )
            self._conn.commit()

    def delete(self, node_id: str) -> None:
        with self._lock:
            self._conn.execute("DELETE FROM nodes WHERE id=?", (node_id,))
            self._conn.commit()

    # ------------------------------------------------------------ backup

    def export(self) -> dict[str, Any]:
        """Everything we store, as plain JSON (for the admin's Backup button)."""
        with self._lock:
            nodes = [dict(r) for r in self._conn.execute("SELECT * FROM nodes ORDER BY name").fetchall()]
            kv = {r[0]: json.loads(r[1]) for r in self._conn.execute("SELECT key, value FROM kv").fetchall()}
        for n in nodes:
            for k in ("info", "status", "latency"):
                n[k] = json.loads(n[k] or "{}")
            n["approved"] = bool(n["approved"])
        return {"nodes": nodes, "kv": kv}

    def restore(self, data: dict[str, Any], skip_kv: set[str] = frozenset()) -> int:
        """Replaces all nodes and settings with a backup. All-or-nothing."""
        nodes = data.get("nodes")
        kv = data.get("kv")
        if not isinstance(nodes, list) or not isinstance(kv, dict):
            raise ValueError("not a HouseCast backup (missing nodes/kv)")
        rows = []
        for n in nodes:
            if not isinstance(n, dict) or not n.get("id"):
                raise ValueError("bad node entry in backup")
            rows.append((
                str(n["id"]), str(n.get("name") or n["id"]), int(bool(n.get("approved"))),
                float(n.get("created") or time.time()), n.get("last_seen"),
                json.dumps(n.get("info") or {}), json.dumps(n.get("status") or {}), json.dumps(n.get("latency") or {}),
            ))
        with self._lock:
            try:
                self._conn.execute("DELETE FROM nodes")
                self._conn.executemany(
                    "INSERT INTO nodes (id, name, approved, created, last_seen, info, status, latency) VALUES (?,?,?,?,?,?,?,?)",
                    rows,
                )
                keep = list(skip_kv)
                if keep:
                    self._conn.execute(f"DELETE FROM kv WHERE key NOT IN ({','.join('?' * len(keep))})", keep)
                else:
                    self._conn.execute("DELETE FROM kv")
                self._conn.executemany(
                    "INSERT OR REPLACE INTO kv (key, value) VALUES (?, ?)",
                    [(k, json.dumps(v)) for k, v in kv.items() if k not in skip_kv],
                )
                self._conn.commit()
            except Exception:
                self._conn.rollback()
                raise
        return len(rows)

"""The one Snapcast FIFO, shared by every audio source (Plex, Spotify).

Exactly one source owns the speakers at a time. A source takes them with
claim() when someone starts playing on it (last cast wins); the previous
owner is told to stand down through the callback it registered, and its
writes are refused from then on, so two sources never interleave.
"""
from __future__ import annotations

import contextlib
import logging
import os
import threading
from typing import Callable

log = logging.getLogger("housecast.output")

BYTES_PER_MS = 48000 * 2 * 2 // 1000  # 48 kHz, 16-bit, stereo = 192
CHUNK = BYTES_PER_MS * 20  # 20 ms; under PIPE_BUF, so one write is atomic


class Output:
    def __init__(self, fifo: str):
        self.fifo = fifo
        self._fd: int | None = None
        self._wlock = threading.Lock()
        self._lock = threading.Lock()
        self.owner: str | None = None
        self._on_lost: dict[str, Callable[[str], None]] = {}

    def on_lost(self, source: str, cb: Callable[[str], None]) -> None:
        """cb(new_owner) runs (on the claimer's thread) when another source takes over."""
        self._on_lost[source] = cb

    def claim(self, source: str) -> None:
        with self._lock:
            prev, self.owner = self.owner, source
        if prev and prev != source:
            log.info("speakers: %s -> %s", prev, source)
            cb = self._on_lost.get(prev)
            if cb:
                try:
                    cb(source)
                except Exception:
                    log.exception("telling %s to stand down failed", prev)

    def release(self, source: str) -> None:
        """A source that stopped for good may let go (nobody owns the speakers then)."""
        with self._lock:
            if self.owner == source:
                self.owner = None

    def owns(self, source: str) -> bool:
        return self.owner == source

    def write(self, source: str, data: bytes) -> bool:
        """Write PCM if `source` owns the speakers. Blocks on the FIFO's
        back-pressure (snapserver reads in real time). Returns False, writing
        nothing, if someone else owns them. Raises OSError if the FIFO broke
        (the fd is reset, so the next write reopens it)."""
        if self.owner != source:
            return False
        with self._wlock:
            if self.owner != source:
                return False
            try:
                if self._fd is None:
                    # Blocks until snapserver has the FIFO open for reading.
                    self._fd = os.open(self.fifo, os.O_WRONLY)
                os.write(self._fd, data)
            except OSError:
                with contextlib.suppress(OSError):
                    if self._fd is not None:
                        os.close(self._fd)
                self._fd = None
                raise
        return True

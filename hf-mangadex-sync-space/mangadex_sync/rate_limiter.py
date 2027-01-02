"""Persistent SQLite-backed rate limiter shared across restarts."""

from __future__ import annotations

import random
import time
from typing import Callable, Optional


class RateLimiter:
    """Enforces minimum intervals and persisted cooldowns per upstream API."""

    def __init__(
        self,
        db,
        name: str,
        min_interval_sec: float,
        *,
        cooldown_every: int = 0,
        cooldown_sec: float = 0.0,
        clock: Callable[[], float] = time.time,
        sleeper: Callable[[float], None] = time.sleep,
    ) -> None:
        self.db = db
        self.name = name
        self.min_interval_sec = max(0.0, float(min_interval_sec))
        self.cooldown_every = max(0, int(cooldown_every))
        self.cooldown_sec = max(0.0, float(cooldown_sec))
        self._clock = clock
        self._sleeper = sleeper
        self._count = 0

    def wait(self) -> float:
        """Sleep until the next request is allowed, returning seconds waited."""
        now = self._clock()
        next_allowed = self.db.get_next_allowed_at(self.name)
        wait_for = max(0.0, next_allowed - now)
        if wait_for > 0:
            self._sleeper(wait_for)
            now = self._clock()

        self._count += 1
        interval = self.min_interval_sec
        if self.cooldown_every > 0 and self._count % self.cooldown_every == 0:
            interval = max(interval, self.cooldown_sec)

        self.db.set_next_allowed_at(self.name, now + interval)
        return wait_for

    def backoff(self, retry_after_sec: Optional[float], *, attempt: int = 1, jitter_max: float = 3.0) -> float:
        """Persist a backoff window (e.g. from HTTP 429 or FloodWaitError)."""
        if retry_after_sec is not None and retry_after_sec > 0:
            delay = float(retry_after_sec) + random.uniform(1.0, max(1.0, jitter_max))
        else:
            delay = min(300.0, (2.0 ** min(attempt, 8)) + random.uniform(0.5, 2.0))
        target = self._clock() + delay
        current = self.db.get_next_allowed_at(self.name)
        if target > current:
            self.db.set_next_allowed_at(self.name, target)
        return delay

    def active_cooldown(self) -> float:
        """Remaining cooldown seconds if currently throttled."""
        return max(0.0, self.db.get_next_allowed_at(self.name) - self._clock())

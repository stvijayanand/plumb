"""Velocity counting: every attempt is counted in Redis during the call, before the
rules read the counts, so a card-testing burst is declined at its threshold.

One round trip (a Lua script, atomic): set a per-attempt marker with NX; if the
marker is new, add the attempt to each velocity key's sorted set (score = wall-clock
ms) and trim what fell out of the window; either way return the counts. A re-ask,
or a concurrent call for the same attempt id, finds the marker and only reads."""

import hashlib
from collections.abc import Callable
from dataclasses import dataclass
from datetime import UTC, datetime

from redis.asyncio import Redis

WINDOW_SECONDS = 600  # the velocity window: the longest (and only) window
# The marker outlives the window, so a late re-ask can't be counted a second time.
MARKER_TTL_SECONDS = 2 * WINDOW_SECONDS

# KEYS: marker, payment-method attempts, [payer attempts, payer's payment methods]
# ARGV: now ms, window ms, marker ttl ms, attempt id, payment method id
# Returns {method attempts, payer attempts, payer distinct methods}; -1 with no payer.
_COUNT = """
local now, window, marker_ttl = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3])
local cutoff = now - window
local is_new = redis.call('SET', KEYS[1], '1', 'NX', 'PX', marker_ttl)
local counts = {}
for i = 2, #KEYS do
  if is_new then
    -- the payer's methods set holds each method once, scored by its last use
    local member = ARGV[4]
    if i == 4 then member = ARGV[5] end
    redis.call('ZADD', KEYS[i], now, member)
    redis.call('PEXPIRE', KEYS[i], window)
  end
  redis.call('ZREMRANGEBYSCORE', KEYS[i], '-inf', '(' .. cutoff)
  counts[#counts + 1] = redis.call('ZCARD', KEYS[i])
end
if #counts == 1 then counts[2] = -1; counts[3] = -1 end
return counts
"""


@dataclass(frozen=True)
class Counts:
    method_attempts: int
    payer_attempts: int | None
    payer_distinct_methods: int | None

    def as_features(self) -> dict:
        """What the feature snapshot records; the window travels with the counts."""
        return {
            "window_seconds": WINDOW_SECONDS,
            "method_attempts": self.method_attempts,
            "payer_attempts": self.payer_attempts,
            "payer_distinct_methods": self.payer_distinct_methods,
        }


def _digest(value: str) -> str:
    return hashlib.sha256(value.encode()).hexdigest()[:32]


class Velocity:
    def __init__(
        self,
        redis: Redis,
        now: Callable[[], datetime] = lambda: datetime.now(UTC),
    ):
        self._redis = redis
        self._now = now
        self._script = redis.register_script(_COUNT)

    async def ping(self) -> None:
        await self._redis.ping()

    async def count(self, request: dict) -> Counts:
        merchant = request["merchant_id"]
        method_id = (request.get("payment_method") or {}).get("fingerprint") or request["psp_token"]
        payer = (request.get("payer") or {}).get("reference")
        prefix = f"velocity:{_digest(merchant)}"
        keys = [
            f"{prefix}:attempt:{request['attempt_id']}",
            f"{prefix}:method:{_digest(method_id)}",
        ]
        if payer:
            keys += [f"{prefix}:payer:{_digest(payer)}", f"{prefix}:payer-methods:{_digest(payer)}"]
        now_ms = int(self._now().timestamp() * 1000)
        raw = await self._script(
            keys=keys,
            args=[
                now_ms,
                WINDOW_SECONDS * 1000,
                MARKER_TTL_SECONDS * 1000,
                request["attempt_id"],
                _digest(method_id),
            ],
        )
        method, payer_attempts, distinct = (int(n) for n in raw)
        if payer:
            return Counts(method, payer_attempts, distinct)
        return Counts(method, None, None)

"""Velocity counting: every attempt is counted in Redis during the call, before the
rules read the counts, so a card-testing burst is declined at its threshold.

One round trip (a Lua script, atomic): set a per-attempt marker with NX; if the
marker is new, add the attempt to each velocity key's sorted set (score = wall-clock
ms) and trim what fell out of the window; either way return the counts. A re-ask,
or a concurrent call for the same attempt id, finds the marker and only reads.

The same round trip keeps the payer's activity (#172): their attempts and amounts over
longer windows, and the time since their last attempt. No rule reads it; it is for the
fraud model (risk.features)."""

import hashlib
from collections.abc import Callable
from dataclasses import dataclass
from datetime import UTC, datetime

from redis.asyncio import Redis

WINDOW_SECONDS = 600  # the velocity window: the only window a rule reads
ACTIVITY_WINDOWS = {"1h": 3600, "24h": 24 * 3600, "7d": 7 * 24 * 3600}
# Bounds what one payer's activity costs to keep and to read: past this many attempts in
# 7 days the older ones drop out, and the counts and sums stop there.
ACTIVITY_CAP = 200
# The marker outlives the window, so a late re-ask can't be counted a second time.
MARKER_TTL_SECONDS = 2 * WINDOW_SECONDS

# KEYS: marker, payment-method attempts, [payer attempts, payer's payment methods,
#       payer's activity]
# ARGV: now ms, window ms, marker ttl ms, attempt id, payment method id, amount,
#       activity cap, activity windows ms (ascending)
# Returns {method attempts, payer attempts, payer distinct methods}, -1 with no payer;
# with one, then {attempts, amount} for each activity window and the ms since the payer's
# previous attempt (-1 if there is none).
_COUNT = """
local now, window, marker_ttl = tonumber(ARGV[1]), tonumber(ARGV[2]), tonumber(ARGV[3])
local cutoff = now - window
local is_new = redis.call('SET', KEYS[1], '1', 'NX', 'PX', marker_ttl)
local counts = {}
for i = 2, math.min(#KEYS, 4) do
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
if #counts == 1 then counts[2] = -1; counts[3] = -1; return counts end
local activity, longest = KEYS[5], tonumber(ARGV[#ARGV])
if is_new then
  redis.call('ZADD', activity, 'NX', now, ARGV[4] .. ':' .. ARGV[6])
  redis.call('PEXPIRE', activity, longest)
end
redis.call('ZREMRANGEBYSCORE', activity, '-inf', '(' .. (now - longest))
redis.call('ZREMRANGEBYRANK', activity, 0, -(tonumber(ARGV[7]) + 1))
local entries = redis.call('ZRANGE', activity, 0, -1, 'WITHSCORES')
local previous = -1
for w = 8, #ARGV do counts[#counts + 1] = 0; counts[#counts + 1] = 0 end
for e = 1, #entries, 2 do
  local attempt, amount = string.match(entries[e], '^(.*):(%d+)$')
  local age = math.max(0, now - tonumber(entries[e + 1]))
  for w = 8, #ARGV do
    if age <= tonumber(ARGV[w]) then
      local at = 4 + 2 * (w - 8)
      counts[at] = counts[at] + 1
      counts[at + 1] = counts[at + 1] + tonumber(amount)
    end
  end
  if attempt ~= ARGV[4] and (previous < 0 or age < previous) then previous = age end
end
counts[#counts + 1] = previous
return counts
"""


@dataclass(frozen=True)
class Counts:
    method_attempts: int
    payer_attempts: int | None
    payer_distinct_methods: int | None
    # What the snapshot records as the payer's activity; None with no payer reference.
    activity: dict | None = None

    def as_features(self) -> dict:
        """What the feature snapshot records; the window travels with the counts."""
        return {
            "window_seconds": WINDOW_SECONDS,
            "method_attempts": self.method_attempts,
            "payer_attempts": self.payer_attempts,
            "payer_distinct_methods": self.payer_distinct_methods,
        }


def digest(value: str) -> str:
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
        prefix = f"velocity:{digest(merchant)}"
        keys = [
            f"{prefix}:attempt:{request['attempt_id']}",
            f"{prefix}:method:{digest(method_id)}",
        ]
        if payer:
            keys += [
                f"{prefix}:payer:{digest(payer)}",
                f"{prefix}:payer-methods:{digest(payer)}",
                f"{prefix}:payer-activity:{digest(payer)}",
            ]
        now_ms = int(self._now().timestamp() * 1000)
        raw = await self._script(
            keys=keys,
            args=[
                now_ms,
                WINDOW_SECONDS * 1000,
                MARKER_TTL_SECONDS * 1000,
                request["attempt_id"],
                digest(method_id),
                request["amount_cents"],
                ACTIVITY_CAP,
                *(seconds * 1000 for seconds in ACTIVITY_WINDOWS.values()),
            ],
        )
        method, payer_attempts, distinct, *rest = (int(n) for n in raw)
        if payer:
            return Counts(method, payer_attempts, distinct, _activity(rest))
        return Counts(method, None, None)


def _activity(raw: list[int]) -> dict:
    """{attempts_<window>, amount_cents_<window>, ..., seconds_since_previous_attempt}. The
    counts and sums include the attempt being decided."""
    *totals, previous_ms = raw
    activity = {}
    for i, window in enumerate(ACTIVITY_WINDOWS):
        activity[f"attempts_{window}"] = totals[2 * i]
        activity[f"amount_cents_{window}"] = totals[2 * i + 1]
    activity["seconds_since_previous_attempt"] = None if previous_ms < 0 else previous_ms / 1000
    return activity

"""A payer's history, learned from payments that went through (design doc section 7).

The features consumer writes it: when a payment is captured (card) or succeeded (ACH),
its payment method joins the payer's paid-with set and its amount joins the payer's
sample, the last 50 amounts. A payment with no payer reference adds only to its
payment method's own sample. The decision call reads it back in one pipelined round
trip, and the rules read the copy in the snapshot, never Redis.

Writes are one Lua script, idempotent per payment id: a marker set with NX gates them,
so a duplicate event, a redrive or a rebuild from the topic changes nothing more."""

from redis.asyncio import Redis

from risk.velocity import digest

SAMPLE_SIZE = 50
# Kafka keeps 30 days of events, so no duplicate can arrive after the marker expires.
MARKER_TTL_SECONDS = 31 * 24 * 3600

# KEYS: marker, [payer's payment methods, payer's amounts], [payment method's amounts]
# ARGV: sample size, marker ttl ms, amount, payment method digest ("" for none),
#       has payer ("1" or "0")
# Returns 1 if the payment was new, 0 if it had been applied.
_RECORD = """
if redis.call('SET', KEYS[1], '1', 'NX', 'PX', ARGV[2]) == false then return 0 end
local size, amount, method, has_payer = tonumber(ARGV[1]) - 1, ARGV[3], ARGV[4], ARGV[5]
local i = 2
if has_payer == '1' then
  if method ~= '' then redis.call('SADD', KEYS[i], method) end
  redis.call('LPUSH', KEYS[i + 1], amount)
  redis.call('LTRIM', KEYS[i + 1], 0, size)
  i = i + 2
end
if method ~= '' then
  redis.call('LPUSH', KEYS[i], amount)
  redis.call('LTRIM', KEYS[i], 0, size)
end
return 1
"""


class History:
    def __init__(self, redis: Redis):
        self._redis = redis
        self._script = redis.register_script(_RECORD)

    async def record(
        self,
        *,
        payment_id: str,
        merchant_id: str,
        payer_reference: str | None,
        fingerprint: str | None,
        amount_cents: int,
    ) -> bool:
        """Applies a payment that went through; False if it had been applied already.
        A payment with neither a payer reference nor a fingerprint teaches nothing."""
        prefix = f"history:{digest(merchant_id)}"
        keys = [f"{prefix}:applied:{payment_id}"]
        if payer_reference:
            keys += [
                f"{prefix}:payer-methods:{digest(payer_reference)}",
                f"{prefix}:payer-amounts:{digest(payer_reference)}",
            ]
        if fingerprint:
            keys.append(f"{prefix}:method-amounts:{digest(fingerprint)}")
        if len(keys) == 1:
            return False
        applied = await self._script(
            keys=keys,
            args=[
                SAMPLE_SIZE,
                MARKER_TTL_SECONDS * 1000,
                amount_cents,
                digest(fingerprint) if fingerprint else "",
                "1" if payer_reference else "0",
            ],
        )
        return bool(applied)

    async def claim_epoch(self) -> bool:
        """True if this Redis holds no history epoch yet: it is new or was lost, so
        whatever the consumer believes it applied is gone. The epoch is the marker the
        consumer sets once, so it knows next time that the history is still there."""
        return bool(await self._redis.set("history:epoch", "1", nx=True))

    async def read(self, request: dict) -> dict:
        """What the rules read, as the snapshot holds it, in one pipelined round trip.
        None is unknown: no payer reference, or (for the method) no fingerprint."""
        payer = (request.get("payer") or {}).get("reference")
        fingerprint = (request.get("payment_method") or {}).get("fingerprint")
        if not payer:
            return {"payment_method_paid_before": None, "payer_amounts_cents": None}
        prefix = f"history:{digest(request['merchant_id'])}"
        pipe = self._redis.pipeline(transaction=False)
        if fingerprint:
            pipe.sismember(f"{prefix}:payer-methods:{digest(payer)}", digest(fingerprint))
        pipe.lrange(f"{prefix}:payer-amounts:{digest(payer)}", 0, SAMPLE_SIZE - 1)
        results = await pipe.execute()
        known = bool(results[0]) if fingerprint else None
        return {
            "payment_method_paid_before": known,
            "payer_amounts_cents": [int(a) for a in results[-1]],
        }

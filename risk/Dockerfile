# The risk decision service's image, built from the repository root (it needs
# schemas/risk, shared with the orchestrator):
#   docker build -f risk/Dockerfile -t plumb/risk .
# Configured by environment: RISK_DATABASE_URL (the service's role),
# RISK_MIGRATOR_DATABASE_URL (to apply its migrations at start), RISK_REDIS_URL
# (the velocity counts and the payer's history), RISK_KAFKA_BOOTSTRAP_SERVERS (for
# the features consumer: `risk consume`, `risk redrive`, and the outbox relay: `risk
# relay`, which also needs RISK_RELAY_DATABASE_URL, and the shadow scorer: `risk
# shadow`, which also needs RISK_CHALLENGER_RULE_SET), and optionally
# RISK_RULE_SET, RISK_DB_TIMEOUT_SECONDS and RISK_REDIS_TIMEOUT_SECONDS.

FROM python:3.13-slim
COPY --from=ghcr.io/astral-sh/uv:0.8 /uv /usr/local/bin/uv
# Trust any extra CA certificates in infra/docker/extra-ca (for HTTPS-inspecting
# antivirus or proxies; see the README there). Usually there are none. Also
# installs curl, for the Compose health check, and libgomp1, which LightGBM needs.
COPY infra/docker/extra-ca/ /tmp/extra-ca/
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl ca-certificates libgomp1 \
    && rm -rf /var/lib/apt/lists/* \
    && for cert in /tmp/extra-ca/*.pem /tmp/extra-ca/*.crt; do \
        [ -f "$cert" ] || continue; \
        cp "$cert" "/usr/local/share/ca-certificates/extra-$(basename "$cert" .pem).crt"; \
    done \
    && update-ca-certificates
# uv reads the system certificate store, so the extra certificates apply.
ENV UV_NATIVE_TLS=1
WORKDIR /app/risk
COPY risk/pyproject.toml risk/uv.lock risk/.python-version ./
RUN uv sync --locked --no-dev --no-install-project
COPY risk/src ./src
RUN uv sync --locked --no-dev
COPY schemas/risk /app/schemas/risk
COPY schemas/events/risk.decision.v1.schema.json /app/schemas/events/risk.decision.v1.schema.json
ENV RISK_SCHEMA_DIR=/app/schemas/risk RISK_EVENT_SCHEMA_DIR=/app/schemas/events PATH="/app/risk/.venv/bin:$PATH"
EXPOSE 8090
CMD ["uvicorn", "risk.main:app", "--host", "0.0.0.0", "--port", "8090"]

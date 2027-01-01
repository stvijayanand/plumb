-- The risk decision service's database and roles (a second part of Plumb's
-- role convention, see 01-roles.sql). The service owns its own `risk` database,
-- separate from `plumb`, so nothing but its own roles can reach the decision log.
--
--   risk_migrator  owns the `risk` database and its `risk` schema, and runs the
--                  service's migrations.
--   risk_app       the role the service connects as. It owns nothing; each
--                  migration grants it exactly what it needs.
--   risk_relay     the role the outbox relay connects as (ADR 0009): it reads,
--                  marks and purges outbox rows, and touches nothing else.
--
-- Runs once, as the image's superuser, after 01-roles.sql. The passwords are
-- for local development and tests only.

CREATE ROLE risk_migrator LOGIN PASSWORD 'risk_migrator';
CREATE ROLE risk_app LOGIN PASSWORD 'risk_app';
CREATE ROLE risk_relay LOGIN PASSWORD 'risk_relay';

CREATE DATABASE risk OWNER risk_migrator;
REVOKE ALL ON DATABASE risk FROM PUBLIC;
GRANT CONNECT ON DATABASE risk TO risk_app, risk_relay;

\connect risk

-- Nobody but the superuser creates anything in `public`.
REVOKE ALL ON SCHEMA public FROM PUBLIC;

CREATE SCHEMA risk AUTHORIZATION risk_migrator;
GRANT USAGE ON SCHEMA risk TO risk_app, risk_relay;

ALTER ROLE risk_migrator SET search_path = risk;
ALTER ROLE risk_app SET search_path = risk;
ALTER ROLE risk_relay SET search_path = risk;

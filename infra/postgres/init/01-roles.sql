-- Plumb's Postgres role convention. Runs once, when the database is first
-- initialised, as the image's superuser against the `plumb` database. Docker
-- Compose mounts this directory, and the test-support module copies this file
-- into every Testcontainers Postgres, so tests and local runs see the same
-- permissions.
--
--   plumb_migrator  owns the `plumb` schema and every table in it, and runs
--                   Flyway. Only the owner can change or drop a table.
--   plumb_app       the role the application connects as. It owns nothing and
--                   starts with no rights on any table; each module's
--                   migrations grant it exactly what it needs. Because it owns
--                   nothing, it can never grant itself back a right a
--                   migration revoked (design doc section 5).
--
-- The passwords are for local development and tests only.

CREATE ROLE plumb_migrator LOGIN PASSWORD 'plumb_migrator';
CREATE ROLE plumb_app LOGIN PASSWORD 'plumb_app';
CREATE ROLE plumb_relay LOGIN PASSWORD 'plumb_relay';

REVOKE ALL ON DATABASE plumb FROM PUBLIC;
GRANT CONNECT ON DATABASE plumb TO plumb_migrator, plumb_app, plumb_relay;

-- Nobody but the superuser creates anything in `public`.
REVOKE ALL ON SCHEMA public FROM PUBLIC;

CREATE SCHEMA plumb AUTHORIZATION plumb_migrator;
GRANT USAGE ON SCHEMA plumb TO plumb_app, plumb_relay;

ALTER ROLE plumb_migrator SET search_path = plumb;
ALTER ROLE plumb_app SET search_path = plumb;
ALTER ROLE plumb_relay SET search_path = plumb;

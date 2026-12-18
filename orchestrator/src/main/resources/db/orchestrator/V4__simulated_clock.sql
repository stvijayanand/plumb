-- The simulated clock (ADR 0015, #97): one row holding simulated time, which
-- stands still until the admin API advances it, and only ever moves forward.
-- The orchestrator inserts the row at plumb.orchestrator.clock-start the first
-- time it reads the clock. Every Java module in the service reads time
-- through it.
CREATE TABLE simulated_clock (
    id  boolean     PRIMARY KEY DEFAULT true CHECK (id),
    now timestamptz NOT NULL
);

GRANT SELECT, INSERT, UPDATE ON simulated_clock TO plumb_app;

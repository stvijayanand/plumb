-- The risk service's reason codes for an attempt's decision (#148), committed in T2 with the rest
-- of the risk outcome (risk_rule_set is there since V1). Null for an attempt with no decision
-- (a fallback, or no outcome yet) and for one decided before this migration.
ALTER TABLE attempt
    ADD COLUMN risk_reason_codes text[];

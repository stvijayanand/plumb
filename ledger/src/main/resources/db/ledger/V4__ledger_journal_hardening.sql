-- The journal's hardening backstops (ADR 0004, design doc section 5 hardening,
-- #71). Posting logic lives in the Java ledger module; these hold the
-- journal's invariants even if that code is wrong. The journal tables are
-- ledger_entry and ledger_line. Balance rows (and later capture records and
-- maturity buckets) are mutable snapshots, not journal tables, and stay
-- writable by the app role.
--
-- Zero sum. A deferred constraint trigger checks, at commit, that every entry
-- has at least two lines and that its lines sum to zero (debits equal
-- credits). The rule has no exceptions by entry kind: a void's lines repeat
-- its pending entry's, as a TigerBeetle void transfer does (EntryKind.VOID,
-- ADR 0004 as amended by #70), so a void is a balanced entry of two or more
-- lines like any other. An entry that closes a pending entry and posts
-- nothing still carries lines; there is no zero-line entry. The check fires
-- both on a new entry, so an entry with no lines is caught, and on a new line,
-- so lines added later to an already committed entry are caught too.

CREATE FUNCTION ledger_entry_must_balance() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    checked_entry_id uuid;
    line_count       bigint;
    net              numeric;
BEGIN
    IF TG_TABLE_NAME = 'ledger_entry' THEN
        checked_entry_id := NEW.id;
    ELSE
        checked_entry_id := NEW.entry_id;
    END IF;

    SELECT count(*),
           coalesce(sum(CASE side WHEN 'DEBIT' THEN amount ELSE -amount END), 0)
    INTO line_count, net
    FROM ledger_line
    WHERE entry_id = checked_entry_id;

    IF line_count < 2 THEN
        RAISE EXCEPTION 'ledger entry % has % line(s); an entry needs at least two',
            checked_entry_id, line_count
            USING ERRCODE = 'check_violation';
    END IF;
    IF net <> 0 THEN
        RAISE EXCEPTION 'ledger entry %''s lines do not sum to zero (debits minus credits = %)',
            checked_entry_id, net
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER ledger_entry_must_balance
    AFTER INSERT ON ledger_entry
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_entry_must_balance();

CREATE CONSTRAINT TRIGGER ledger_line_entry_must_balance
    AFTER INSERT ON ledger_line
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_entry_must_balance();

-- Append-only. Row triggers raise on any UPDATE or DELETE of an entry or a
-- line, and a statement trigger on TRUNCATE, which row triggers don't see.
-- They bind every role, the tables' owner included: a correction is a
-- reversing entry, never an edit.

CREATE FUNCTION ledger_journal_is_append_only() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION '% is append-only: % is not allowed; post a reversing entry instead',
        TG_TABLE_NAME, TG_OP
        USING ERRCODE = 'restrict_violation';
END;
$$;

CREATE TRIGGER ledger_entry_is_append_only
    BEFORE UPDATE OR DELETE ON ledger_entry
    FOR EACH ROW EXECUTE FUNCTION ledger_journal_is_append_only();

CREATE TRIGGER ledger_line_is_append_only
    BEFORE UPDATE OR DELETE ON ledger_line
    FOR EACH ROW EXECUTE FUNCTION ledger_journal_is_append_only();

CREATE TRIGGER ledger_entry_is_not_truncated
    BEFORE TRUNCATE ON ledger_entry
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_journal_is_append_only();

CREATE TRIGGER ledger_line_is_not_truncated
    BEFORE TRUNCATE ON ledger_line
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_journal_is_append_only();

-- Privileges. V3 granted the app role only SELECT and INSERT on the journal;
-- revoking UPDATE, DELETE and TRUNCATE states the rule here rather than
-- relying on what was never granted. The journal tables are owned by the
-- migration role, which runs Flyway and so created them
-- (infra/postgres/init/01-roles.sql): the app role owns nothing, so it can't
-- grant itself these rights back, and the owner is still stopped by the
-- triggers above.
REVOKE UPDATE, DELETE, TRUNCATE ON ledger_entry, ledger_line FROM plumb_app, PUBLIC;

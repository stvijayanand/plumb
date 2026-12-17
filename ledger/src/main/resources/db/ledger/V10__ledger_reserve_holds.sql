-- Reserve holds (design doc section 4, ADR 0006, #78): each merchant's risk
-- reserve, split by the date it is released, 30 calendar days after the
-- settlement that held it back. Settlement adds each merchant's holdback to
-- the hold for its release date; the release run empties the holds that are
-- due; the waterfall's risk reserve step takes from the soonest release date
-- first. The holds sum to the merchant's risk reserve balance.
--
-- A mutable snapshot table, like ledger_maturity_bucket: the journal stays the
-- source of truth for money. A posting changes a merchant's holds only while
-- it holds the lock on that merchant's risk reserve balance row. An emptied
-- hold is deleted rather than left at zero.
--
-- No existing holdback is loaded: a settlement's business date is not in the
-- journal, and no ledger holding risk reserve has been deployed.

CREATE TABLE ledger_reserve_hold (
    merchant_id  text   NOT NULL,
    release_date date   NOT NULL,
    amount       bigint NOT NULL CHECK (amount >= 0),
    PRIMARY KEY (merchant_id, release_date)
);

GRANT SELECT, INSERT, UPDATE, DELETE ON ledger_reserve_hold TO plumb_app;

-- The release run finds the merchants with holds due.
CREATE INDEX ledger_reserve_hold_release_date ON ledger_reserve_hold (release_date);

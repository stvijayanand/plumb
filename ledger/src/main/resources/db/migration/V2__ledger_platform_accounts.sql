-- The platform's accounts (design doc section 4, chart of accounts): PSP
-- clearing for each PSP (ADR 0008's two simulator instances), FBO cash,
-- operating cash, platform fee revenue and PSP fee expense. A new PSP gets its
-- PSP clearing account in a later migration. Owner names match
-- plumb.ledger.Account.

INSERT INTO ledger_account (type, owner, normal_side) VALUES
    ('PSP_CLEARING',         'psp-a',    'DEBIT'),
    ('PSP_CLEARING',         'psp-b',    'DEBIT'),
    ('FBO_CASH',             'platform', 'DEBIT'),
    ('OPERATING_CASH',       'platform', 'DEBIT'),
    ('PLATFORM_FEE_REVENUE', 'platform', 'CREDIT'),
    ('PSP_FEE_EXPENSE',      'platform', 'DEBIT');

INSERT INTO ledger_balance (account_id, merchant_payable)
SELECT id, false FROM ledger_account;

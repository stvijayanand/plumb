/**
 * The double-entry ledger: journal, accounts, balance rows, posting logic and invariants. The only
 * code that writes ledger entries (design doc section 5, ADR 0004). Built under #59.
 *
 * <p>Callers import {@link plumb.ledger.LedgerConfiguration} and record business events through
 * {@link plumb.ledger.Ledger}, inside their own transaction. The schema lives in the Flyway
 * migrations under {@code db/ledger}, with their own history table.
 */
package plumb.ledger;

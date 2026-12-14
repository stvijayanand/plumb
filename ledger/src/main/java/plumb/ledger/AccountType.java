package plumb.ledger;

/**
 * The chart of accounts (design doc section 4): who owns each kind of account and which side is
 * its normal side. Merchant payable accounts are liabilities, credit-normal, and may never have a
 * negative posted balance (design doc section 5; ADRs 0006 and 0014).
 */
public enum AccountType {
    PSP_CLEARING(Owner.PSP, Side.DEBIT),
    FBO_CASH(Owner.PLATFORM, Side.DEBIT),
    OPERATING_CASH(Owner.PLATFORM, Side.DEBIT),
    PLATFORM_FEE_REVENUE(Owner.PLATFORM, Side.CREDIT),
    PSP_FEE_EXPENSE(Owner.PLATFORM, Side.DEBIT),
    UNSETTLED(Owner.MERCHANT, Side.CREDIT),
    MATURING(Owner.MERCHANT, Side.CREDIT),
    AVAILABLE(Owner.MERCHANT, Side.CREDIT),
    RISK_RESERVE(Owner.MERCHANT, Side.CREDIT),
    PAYOUTS_IN_TRANSIT(Owner.MERCHANT, Side.CREDIT),
    DUE_FROM_MERCHANT(Owner.MERCHANT, Side.DEBIT),
    MERCHANT_LOSSES(Owner.MERCHANT, Side.DEBIT);

    /** Who an account of this type belongs to. */
    public enum Owner {
        PLATFORM,
        PSP,
        MERCHANT
    }

    private final Owner owner;
    private final Side normalSide;

    AccountType(Owner owner, Side normalSide) {
        this.owner = owner;
        this.normalSide = normalSide;
    }

    public Owner owner() {
        return owner;
    }

    public Side normalSide() {
        return normalSide;
    }

    /** Part of a merchant's payable, so its posted balance may never go below zero. */
    public boolean merchantPayable() {
        return owner == Owner.MERCHANT && normalSide == Side.CREDIT;
    }

    /**
     * A hot account: one balance row that nearly every capture touches (ADR 0004). Pending legs
     * leave a hot account's balance row alone, so the auth path takes no hot-row lock.
     */
    boolean hot() {
        return this == PSP_CLEARING || this == PLATFORM_FEE_REVENUE;
    }
}

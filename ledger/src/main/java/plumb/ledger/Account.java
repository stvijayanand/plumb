package plumb.ledger;

import java.util.Objects;

/**
 * One ledger account: an account type for one owner. The owner is {@value #PLATFORM} for the
 * platform's own accounts, the PSP's name for PSP clearing, and the merchant id for a merchant's
 * accounts.
 */
public record Account(AccountType type, String owner) {

    static final String PLATFORM = "platform";

    public Account {
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(owner, "owner");
        if (owner.isBlank()) {
            throw new IllegalArgumentException("owner is blank");
        }
        if (type.owner() == AccountType.Owner.PLATFORM && !owner.equals(PLATFORM)) {
            throw new IllegalArgumentException(type + " belongs to the platform, not " + owner);
        }
    }

    public static Account pspClearing(String psp) {
        return new Account(AccountType.PSP_CLEARING, psp);
    }

    public static Account fboCash() {
        return new Account(AccountType.FBO_CASH, PLATFORM);
    }

    public static Account operatingCash() {
        return new Account(AccountType.OPERATING_CASH, PLATFORM);
    }

    public static Account platformFeeRevenue() {
        return new Account(AccountType.PLATFORM_FEE_REVENUE, PLATFORM);
    }

    public static Account pspFeeExpense() {
        return new Account(AccountType.PSP_FEE_EXPENSE, PLATFORM);
    }

    /** One of a merchant's seven accounts. */
    public static Account merchant(String merchantId, AccountType type) {
        if (type.owner() != AccountType.Owner.MERCHANT) {
            throw new IllegalArgumentException(type + " is not a merchant account");
        }
        return new Account(type, merchantId);
    }

    public static Account unsettled(String merchantId) {
        return merchant(merchantId, AccountType.UNSETTLED);
    }
}

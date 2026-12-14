package plumb.pspsimulator;

/**
 * The Nacha return codes the simulator can produce, each with the category ADR 0008 maps it to.
 * The category decides what Plumb does next: insufficient funds allows reinitiation, unauthorized
 * revokes the mandate, other fails the payment.
 */
enum AchReturnCode {
    R01(Category.INSUFFICIENT_FUNDS),
    R02(Category.OTHER),
    R03(Category.OTHER),
    R04(Category.OTHER),
    R10(Category.UNAUTHORIZED),
    R29(Category.UNAUTHORIZED);

    enum Category implements WireName {
        INSUFFICIENT_FUNDS,
        UNAUTHORIZED,
        OTHER
    }

    final Category category;

    AchReturnCode(Category category) {
        this.category = category;
    }
}

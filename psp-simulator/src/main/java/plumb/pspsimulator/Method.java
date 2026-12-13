package plumb.pspsimulator;

import java.util.Arrays;
import java.util.Optional;

/** A payment method, with what the simulated PSP supports for it. */
enum Method implements WireName {
    CARD("card_", true, true, "none"),
    /** Partial capture doesn't apply to ACH, hence null. */
    ACH("bank_", null, false, "end_of_submit_business_day");

    /** The prefix of the method's scenario tokens. */
    final String tokenPrefix;

    final Boolean partialCapture;
    final boolean partialRefund;
    final String cancelWindow;

    Method(String tokenPrefix, Boolean partialCapture, boolean partialRefund, String cancelWindow) {
        this.tokenPrefix = tokenPrefix;
        this.partialCapture = partialCapture;
        this.partialRefund = partialRefund;
        this.cancelWindow = cancelWindow;
    }

    static Optional<Method> fromWireName(String wireName) {
        return Arrays.stream(values()).filter(m -> m.wireName().equals(wireName)).findFirst();
    }
}

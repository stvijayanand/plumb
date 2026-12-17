package plumb.orchestrator;

import java.util.Arrays;
import java.util.Optional;

/** A payment method: card or ACH. Each has its own transition table (design doc section 6). */
enum Method {
    CARD,
    ACH;

    String wireName() {
        return name().toLowerCase();
    }

    static Optional<Method> fromWireName(String name) {
        return Arrays.stream(values()).filter(m -> m.wireName().equals(name)).findFirst();
    }
}

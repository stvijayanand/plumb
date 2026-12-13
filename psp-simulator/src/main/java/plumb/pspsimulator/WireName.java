package plumb.pspsimulator;

import java.util.Locale;

/** An enum whose name goes on the wire in lower case: {@code DEBIT_SUCCEEDED} is "debit_succeeded". */
interface WireName {

    String name();

    default String wireName() {
        return name().toLowerCase(Locale.ROOT);
    }
}

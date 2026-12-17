package plumb.ledger;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;

/**
 * One line of a PSP's settlement file that covers a single capture (design doc section 4, ADR
 * 0014). It posts as a {@link BatchSettlementLine} of that one capture, which covers several
 * payments net of fees and refunds.
 *
 * @param lineId the line's id, unique across every PSP's settlement files: the entry ids are
 *     {@code settlement:<line id>} and {@code settlement:<line id>:<merchant id>}, with no PSP in
 *     them
 * @param psp the PSP that settled, whose PSP clearing account the line credits
 * @param paymentId the captured payment the line settles: the line's item detail
 * @param net what the PSP paid into the FBO account for the line, in cents: the captured amount
 *     less the PSP fee. The ledger checks it against the capture and posts nothing if it differs
 * @param settledOn the business date the settlement landed, on the simulated clock (ADR 0015); a
 *     capture whose maturity date has arrived by then is credited straight to available
 */
public record SettlementLine(
        String lineId, String psp, String paymentId, long net, LocalDate settledOn) {

    public SettlementLine {
        Objects.requireNonNull(lineId, "lineId");
        Objects.requireNonNull(psp, "psp");
        Objects.requireNonNull(paymentId, "paymentId");
        Objects.requireNonNull(settledOn, "settledOn");
    }

    /** The same line as a batch line of its one capture. */
    BatchSettlementLine asBatch() {
        return new BatchSettlementLine(
                lineId, psp, List.of(paymentId), List.of(), List.of(), net, settledOn);
    }
}

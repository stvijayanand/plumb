package plumb.ledger;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/**
 * One line of a PSP's settlement file that covers a batch: several captures, possibly for several
 * merchants, net of PSP fees, refunds and payer ACH returns (design doc section 4, ADR 0014). Its
 * item detail is the captures, refunds and payer ACH returns it nets; a line without item detail
 * can't be posted.
 *
 * @param lineId the line's id, unique across every PSP's settlement files: the entry ids are
 *     {@code settlement:<line id>} and {@code settlement:<line id>:<merchant id>}, with no PSP in
 *     them
 * @param psp the PSP that settled, whose PSP clearing account the line credits
 * @param captures the captured payments the line settles, by payment id
 * @param refunds the refunds the PSP netted in the line, each already recorded with {@link
 *     Ledger#recordRefund}. A refund on a payment the line also settles is a same-batch refund
 * @param achReturns the payer ACH returns the PSP netted in the line, each already recorded with
 *     {@link Ledger#recordPayerAchReturn}. A return of a payment the line also settles is a
 *     same-batch return, and lowers that payment's holdback as a same-batch refund does
 * @param net what the PSP paid into the FBO account for the line, in cents: the captures' amounts
 *     less their PSP fees, less the refunds and payer ACH returns. Negative if those are the
 *     larger. The ledger checks it against the items and posts nothing if it differs
 * @param settledOn the business date the settlement landed, on the simulated clock (ADR 0015); a
 *     capture whose maturity date has arrived by then is credited straight to available
 */
public record BatchSettlementLine(
        String lineId,
        String psp,
        List<String> captures,
        List<Refund> refunds,
        List<PayerAchReturn> achReturns,
        long net,
        LocalDate settledOn) {

    public BatchSettlementLine {
        Objects.requireNonNull(lineId, "lineId");
        Objects.requireNonNull(psp, "psp");
        captures = List.copyOf(captures);
        refunds = List.copyOf(refunds);
        achReturns = List.copyOf(achReturns);
        Objects.requireNonNull(settledOn, "settledOn");
    }

    String businessKey() {
        return BusinessKeys.settlement(lineId);
    }

    /** The items in a canonical order, so the same line hashes the same whatever order they came in. */
    byte[] payloadHash() {
        List<Object> fields = new ArrayList<>(List.of("settlement", lineId, psp, net, settledOn));
        fields.add("captures");
        fields.addAll(captures.stream().sorted().toList());
        fields.add("refunds");
        for (Refund refund : sortedRefunds()) {
            fields.addAll(List.of(refund.refundId(), refund.paymentId(), refund.amount()));
        }
        // Only a line with returns names them, so a line without any hashes as it did before.
        if (!achReturns.isEmpty()) {
            fields.add("ach-returns");
            for (PayerAchReturn achReturn : sortedAchReturns()) {
                fields.addAll(List.of(achReturn.paymentId(), achReturn.amount()));
            }
        }
        return Hashing.payloadHash(fields.toArray());
    }

    List<Refund> sortedRefunds() {
        return refunds.stream().sorted(Comparator.comparing(Refund::refundId)).toList();
    }

    List<PayerAchReturn> sortedAchReturns() {
        return achReturns.stream().sorted(Comparator.comparing(PayerAchReturn::paymentId)).toList();
    }
}

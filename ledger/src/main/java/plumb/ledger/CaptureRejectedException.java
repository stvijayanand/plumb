package plumb.ledger;

/**
 * A capture that doesn't fit the authorization it closes: more than the pending entry's amount, or
 * against different accounts. The payment state machine never asks for one (design doc section 5),
 * so this is a bug to fix, and the capture posts nothing.
 */
public final class CaptureRejectedException extends LedgerException {

    private static final long serialVersionUID = 1L;

    CaptureRejectedException(String paymentId, String reason) {
        super("Capture of payment " + paymentId + " rejected: " + reason);
    }
}

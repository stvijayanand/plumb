package plumb.pspsimulator;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Duration;
import org.springframework.http.ResponseEntity;

/**
 * An answer to a PSP client: status, JSON body and, for 429, a {@code Retry-After}. Each status
 * maps onto one of ADR 0008's results; see the module README.
 *
 * @param replayable whether the answer is stored under the call's idempotency key. Only answers
 *     from the operation are, and of those not {@code no_payment}: the payment may arrive later
 */
record Reply(int status, Object body, Duration retryAfter, boolean replayable) {

    static Reply of(int status, Object body) {
        return new Reply(status, body, null, true);
    }

    /** The body of every answer that isn't a success: {@code error} says which result it is. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Error(String psp, String error, String reason, String decline, String pspCode) {}

    static Reply invalid(String psp, String reason) {
        return of(400, new Error(psp, "invalid_request", reason, null, null));
    }

    static Reply declined(String psp, Decline decline, String pspCode) {
        return of(402, new Error(psp, "declined", null, decline.wireName(), pspCode));
    }

    static Reply noRecord(String psp) {
        return of(404, new Error(psp, "no_record", null, null, null));
    }

    static Reply rejected(String psp, String reason) {
        return of(409, new Error(psp, "rejected", reason, null, null));
    }

    /** A mutating call for an attempt the PSP has never seen. Not stored. */
    static Reply noPayment(String psp) {
        return new Reply(409, new Error(psp, "rejected", "no_payment", null, null), null, false);
    }

    static Reply retryLater(String psp, String reason, Duration after) {
        return new Reply(429, new Error(psp, "retry_later", reason, null, null), after, true);
    }

    /** Identical whether or not the operation ran: a client can't tell, which is the point. */
    static Reply serverError(String psp) {
        return of(500, new Error(psp, "internal_error", null, null, null));
    }

    ResponseEntity<Object> toResponse() {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(status);
        if (retryAfter != null) {
            long seconds = Math.max(1, (retryAfter.toMillis() + 999) / 1000);
            response.header("Retry-After", Long.toString(seconds));
        }
        return response.body(body);
    }
}

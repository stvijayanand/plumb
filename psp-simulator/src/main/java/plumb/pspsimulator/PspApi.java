package plumb.pspsimulator;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The PSP API: the PSP calls of the payment state machine (ADR 0008), in Plumb's own shape.
 * Mutating calls carry the PSP idempotency key in an {@code Idempotency-Key} header. Every call
 * here, queries included, is subject to the chaos profile's "all timeouts".
 */
@RestController
@RequestMapping("/v1")
final class PspApi {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final Psp psp;

    PspApi(Psp psp) {
        this.psp = psp;
    }

    @PostMapping("/card/authorize")
    ResponseEntity<Object> authorize(
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
            @RequestBody Psp.AuthorizeRequest request) {
        return psp.authorize(key, request).toResponse();
    }

    @PostMapping("/card/capture")
    ResponseEntity<Object> capture(
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
            @RequestBody Psp.CaptureRequest request) {
        return psp.capture(key, request).toResponse();
    }

    @PostMapping("/card/void")
    ResponseEntity<Object> voidPayment(
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
            @RequestBody Psp.VoidRequest request) {
        return psp.voidPayment(key, request).toResponse();
    }

    @PostMapping("/ach/submit")
    ResponseEntity<Object> submit(
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
            @RequestBody Psp.SubmitRequest request) {
        return psp.submit(key, request).toResponse();
    }

    @PostMapping("/ach/cancel")
    ResponseEntity<Object> cancel(
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
            @RequestBody Psp.CancelRequest request) {
        return psp.cancel(key, request).toResponse();
    }

    @PostMapping("/refunds")
    ResponseEntity<Object> refund(
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key,
            @RequestBody Psp.RefundRequest request) {
        return psp.refund(key, request).toResponse();
    }

    @GetMapping("/payments/{attemptId}")
    ResponseEntity<Object> queryPayment(@PathVariable String attemptId) {
        return psp.queryPayment(attemptId).toResponse();
    }

    @GetMapping("/refunds/{refundId}")
    ResponseEntity<Object> queryRefund(@PathVariable String refundId) {
        return psp.queryRefund(refundId).toResponse();
    }

    @GetMapping("/capabilities/{method}")
    ResponseEntity<Object> capabilities(@PathVariable String method) {
        return psp.capabilities(method).toResponse();
    }
}

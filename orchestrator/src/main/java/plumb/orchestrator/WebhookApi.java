package plumb.orchestrator;

import java.time.DateTimeException;
import java.time.Instant;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Webhook intake (design doc section 3): {@code POST /webhooks/{psp}} takes a PSP fact signed with
 * that PSP's secret ({@link WebhookSignature}) and stores it in the {@link Inbox}, once per PSP and
 * event id. It answers 2xx only after the inbox row commits, so a fact the PSP sees acknowledged is
 * never lost, and anything else makes the PSP deliver it again. A bad signature, or a fact that
 * says it is another PSP's, is a 400 and stores nothing.
 */
@RestController
class WebhookApi {

    static final String SIGNATURE_HEADER = "Psp-Signature";

    private static final Logger log = LoggerFactory.getLogger(WebhookApi.class);

    private final OrchestratorProperties properties;
    private final TransactionTemplate transactions;
    private final Inbox inbox;
    private final JsonMapper json;

    WebhookApi(
            OrchestratorProperties properties,
            TransactionTemplate transactions,
            Inbox inbox,
            JsonMapper json) {
        this.properties = properties;
        this.transactions = transactions;
        this.inbox = inbox;
        this.json = json;
    }

    @PostMapping("/webhooks/{psp}")
    ResponseEntity<Object> receive(
            @PathVariable String psp,
            @RequestHeader(name = SIGNATURE_HEADER, required = false) String signature,
            @RequestBody(required = false) byte[] body) {
        if (!properties.hasPsp(psp)) {
            return ApiError.of(HttpStatus.NOT_FOUND, "not_found", null);
        }
        byte[] signed = body == null ? new byte[0] : body;
        // Signatures are signed and checked on the wall clock, not simulated time.
        if (!WebhookSignature.verifies(
                signature,
                signed,
                properties.psp(psp).webhookSecret(),
                Instant.now(),
                properties.webhookTolerance())) {
            log.warn("Rejected a webhook for {} with a bad signature", psp);
            return ApiError.invalid("invalid_signature");
        }
        PspFact fact;
        try {
            fact = SimulatorPspGateway.fact(json.readTree(signed));
        } catch (JacksonException | IllegalArgumentException | DateTimeException e) {
            log.warn("Rejected an unreadable webhook for {}: {}", psp, e.toString());
            return ApiError.invalid("malformed_fact");
        }
        if (!fact.psp().equals(psp)) {
            return ApiError.invalid("wrong_psp");
        }
        boolean stored;
        try {
            stored = transactions.execute(status -> inbox.store(fact));
        } catch (RuntimeException e) {
            if (!DatabaseStalls.isStall(e)) {
                throw e;
            }
            // Not stored: no 2xx, so the PSP delivers it again.
            log.warn("Postgres stalled storing PSP fact {} {}", psp, fact.eventId(), e);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.RETRY_AFTER, "1")
                    .body(ApiError.SERVICE_UNAVAILABLE);
        }
        return ResponseEntity.ok(Map.of("received", true, "duplicate", !stored));
    }
}

package plumb.orchestrator;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BiFunction;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The merchant-facing payment API. The merchant is the one whose API key the request carries
 * ({@link ApiKeyFilter}). Amounts are integer USD cents.
 */
@RestController
class PaymentApi {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";

    private final CreatePayment createPayment;
    private final CreateLatency createLatency;
    private final VoidPayment voidPayment;
    private final CancelPayment cancelPayment;
    private final RefundPayment refundPayment;
    private final Payments payments;
    private final Refunds refunds;
    private final JsonMapper json;

    PaymentApi(
            CreatePayment createPayment,
            CreateLatency createLatency,
            VoidPayment voidPayment,
            CancelPayment cancelPayment,
            RefundPayment refundPayment,
            Payments payments,
            Refunds refunds,
            JsonMapper json) {
        this.createPayment = createPayment;
        this.createLatency = createLatency;
        this.voidPayment = voidPayment;
        this.cancelPayment = cancelPayment;
        this.refundPayment = refundPayment;
        this.payments = payments;
        this.refunds = refunds;
        this.json = json;
    }

    /**
     * Creates a payment: {@code amount} (USD cents), {@code method}, {@code pspToken} and {@code
     * invoiceReference}, and optional {@code payer} and {@code payment_method} objects
     * ({@link PayerContext}), with a required {@code Idempotency-Key}. A request that fails validation
     * is a 400 and saves nothing, so the key can be used again with a fixed body.
     */
    @PostMapping("/payments")
    ResponseEntity<Object> create(
            @RequestAttribute(ApiKeyFilter.MERCHANT_ID) String merchantId,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String idempotencyKey,
            @RequestBody(required = false) String body) {
        Optional<ResponseEntity<Object>> invalid = invalidKey(idempotencyKey);
        if (invalid.isPresent()) {
            return invalid.get();
        }
        JsonNode request;
        try {
            request = json.readTree(body == null ? "" : body);
        } catch (JacksonException e) {
            return ApiError.invalid("malformed_body");
        }
        if (!request.isObject()) {
            return ApiError.invalid("malformed_body");
        }
        JsonNode amount = request.path("amount");
        if (!amount.isIntegralNumber() || !amount.canConvertToLong() || amount.asLong() <= 0) {
            return ApiError.invalid("amount_must_be_positive_cents");
        }
        Optional<Method> method = Method.fromWireName(request.path("method").asString(""));
        if (method.isEmpty()) {
            return ApiError.invalid("unknown_method");
        }
        String pspToken = text(request, "pspToken");
        if (pspToken == null) {
            return ApiError.invalid("psp_token_required");
        }
        String invoiceReference = text(request, "invoiceReference");
        if (invoiceReference == null || invoiceReference.length() > 255) {
            return ApiError.invalid("invoice_reference_required");
        }
        PayerContext.Read context = PayerContext.read(request);
        if (!context.valid()) {
            return ApiError.invalid(context.error());
        }
        Reply reply =
                createLatency.measure(() -> createPayment.create(
                        new CreatePayment.Request(
                                merchantId,
                                idempotencyKey,
                                requestHash(CreatePayment.ENDPOINT, request),
                                method.get(),
                                amount.asLong(),
                                pspToken,
                                invoiceReference,
                                context.payer(),
                                context.paymentMethod())));
        return answer(reply);
    }

    /**
     * Voids a card payment that is <i>authorized</i> or <i>in review</i>, with a required {@code
     * Idempotency-Key}; the body, if any, is a JSON object. Another merchant's payment is a 404 and saves nothing.
     */
    @PostMapping("/payments/{paymentId}/void")
    ResponseEntity<Object> voidPayment(
            @RequestAttribute(ApiKeyFilter.MERCHANT_ID) String merchantId,
            @PathVariable String paymentId,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String idempotencyKey,
            @RequestBody(required = false) String body) {
        return command(
                paymentId,
                idempotencyKey,
                body,
                (id, request) ->
                        answer(
                                voidPayment.voidPayment(
                                        new VoidPayment.Request(
                                                merchantId,
                                                id,
                                                idempotencyKey,
                                                requestHash(VoidPayment.endpoint(id), request)))));
    }

    /**
     * Cancels an ACH payment that is <i>processing</i>, with a required {@code Idempotency-Key};
     * the body, if any, is a JSON object. Another merchant's payment is a 404 and saves nothing.
     */
    @PostMapping("/payments/{paymentId}/cancel")
    ResponseEntity<Object> cancelPayment(
            @RequestAttribute(ApiKeyFilter.MERCHANT_ID) String merchantId,
            @PathVariable String paymentId,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String idempotencyKey,
            @RequestBody(required = false) String body) {
        return command(
                paymentId,
                idempotencyKey,
                body,
                (id, request) ->
                        answer(
                                cancelPayment.cancel(
                                        new CancelPayment.Request(
                                                merchantId,
                                                id,
                                                idempotencyKey,
                                                requestHash(CancelPayment.endpoint(id), request)))));
    }

    /**
     * Refunds a <i>captured</i> card payment, in part and repeatedly up to the captured amount, or
     * a <i>succeeded</i> ACH payment, in full and once: {@code amount} (USD cents), with a required
     * {@code Idempotency-Key}. Another merchant's payment is a 404 and saves nothing.
     */
    @PostMapping("/payments/{paymentId}/refunds")
    ResponseEntity<Object> refund(
            @RequestAttribute(ApiKeyFilter.MERCHANT_ID) String merchantId,
            @PathVariable String paymentId,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String idempotencyKey,
            @RequestBody(required = false) String body) {
        return command(
                paymentId,
                idempotencyKey,
                body,
                (id, request) -> {
                    JsonNode amount = request.path("amount");
                    if (!amount.isIntegralNumber() || !amount.canConvertToLong() || amount.asLong() <= 0) {
                        return ApiError.invalid("amount_must_be_positive_cents");
                    }
                    return answer(
                            refundPayment.refund(
                                    new RefundPayment.Request(
                                            merchantId,
                                            id,
                                            idempotencyKey,
                                            requestHash(RefundPayment.endpoint(id), request),
                                            amount.asLong())));
                });
    }

    /** A refund of the payment. Another merchant's payment, or another payment's refund, is a 404. */
    @GetMapping("/payments/{paymentId}/refunds/{refundId}")
    ResponseEntity<Object> getRefund(
            @RequestAttribute(ApiKeyFilter.MERCHANT_ID) String merchantId,
            @PathVariable String paymentId,
            @PathVariable String refundId) {
        Optional<Payments.Payment> payment =
                uuid(paymentId).flatMap(payments::payment).filter(p -> p.merchantId().equals(merchantId));
        return payment.flatMap(p -> uuid(refundId).flatMap(refunds::refund).filter(r -> r.paymentId().equals(p.id())))
                .<ResponseEntity<Object>>map(refund -> ResponseEntity.ok(PaymentSnapshots.RefundView.of(refund)))
                .orElseGet(() -> ApiError.of(HttpStatus.NOT_FOUND, "not_found", null));
    }

    /**
     * A command on one payment: checks the key and the body, which if any is a JSON object, and
     * runs it. A payment id that isn't one is a 404.
     */
    private ResponseEntity<Object> command(
            String paymentId,
            String idempotencyKey,
            String body,
            BiFunction<UUID, JsonNode, ResponseEntity<Object>> run) {
        Optional<ResponseEntity<Object>> invalid = invalidKey(idempotencyKey);
        if (invalid.isPresent()) {
            return invalid.get();
        }
        JsonNode request;
        try {
            request = json.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (JacksonException e) {
            return ApiError.invalid("malformed_body");
        }
        if (!request.isObject()) {
            return ApiError.invalid("malformed_body");
        }
        Optional<UUID> id = uuid(paymentId);
        if (id.isEmpty()) {
            return ApiError.of(HttpStatus.NOT_FOUND, "not_found", null);
        }
        return run.apply(id.get(), request);
    }

    /** Why the {@code Idempotency-Key} is unusable, if it is; shared with the admin API. */
    static Optional<ResponseEntity<Object>> invalidKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.of(ApiError.invalid("idempotency_key_required"));
        }
        if (idempotencyKey.length() > 255) {
            return Optional.of(ApiError.invalid("idempotency_key_too_long"));
        }
        return Optional.empty();
    }

    /** A command's reply as the answer; shared with the admin API. */
    static ResponseEntity<Object> answer(Reply reply) {
        ResponseEntity.BodyBuilder response =
                ResponseEntity.status(reply.status()).contentType(MediaType.APPLICATION_JSON);
        if (reply.retryable()) {
            response.header(HttpHeaders.RETRY_AFTER, "1");
        }
        return response.body(reply.body());
    }

    /** The payment: its state, attempts and amounts. Another merchant's payment is a 404. */
    @GetMapping("/payments/{paymentId}")
    ResponseEntity<Object> get(
            @RequestAttribute(ApiKeyFilter.MERCHANT_ID) String merchantId,
            @PathVariable String paymentId) {
        return uuid(paymentId)
                .flatMap(payments::payment)
                .filter(payment -> payment.merchantId().equals(merchantId))
                .<ResponseEntity<Object>>map(
                        payment ->
                                ResponseEntity.ok(payments.view(payment)))
                .orElseGet(() -> ApiError.of(HttpStatus.NOT_FOUND, "not_found", null));
    }

    private static String text(JsonNode request, String field) {
        JsonNode value = request.path(field);
        return value.isString() && !value.asString().isBlank() ? value.asString() : null;
    }

    /**
     * SHA-256 over the endpoint and the canonical JSON body: properties sorted by name, so the same
     * request written in another order is the same request (ADR 0007).
     */
    private byte[] requestHash(String endpoint, JsonNode request) {
        return requestHash(json, endpoint, request);
    }

    /** {@link #requestHash(String, JsonNode)} for any endpoint; shared with the admin API. */
    static byte[] requestHash(JsonMapper json, String endpoint, JsonNode request) {
        String canonical = endpoint + "\n" + json.writeValueAsString(canonical(request));
        try {
            return MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object canonical(JsonNode node) {
        if (node.isObject()) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            node.properties().forEach(p -> sorted.put(p.getKey(), canonical(p.getValue())));
            return sorted;
        }
        if (node.isArray()) {
            return node.valueStream().map(PaymentApi::canonical).toList();
        }
        return node;
    }

    static Optional<UUID> uuid(String value) {
        try {
            return Optional.of(UUID.fromString(value));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}

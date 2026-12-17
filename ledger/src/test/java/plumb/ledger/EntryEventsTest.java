package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import plumb.outbox.OutboxEvent;
import tools.jackson.databind.JsonNode;

/**
 * Every entry the ledger writes has exactly one {@code ledger.entries} event in the outbox, keyed
 * by its merchant, whichever module records it (ADR 0009, #92). A call that writes no entry writes
 * no event.
 */
class EntryEventsTest extends LedgerTestBase {

    static final Instant PSP_EXPIRY = Instant.parse("2026-12-20T09:00:00Z");

    String merchantId;
    String paymentId;
    Authorization authorization;

    @BeforeEach
    void aMerchantWithOpenAccounts() {
        merchantId = openMerchant();
        paymentId = newPaymentId();
        authorization = new Authorization(paymentId, merchantId, "psp-a", 100_000, PSP_EXPIRY);
    }

    @Test
    void anAuthorizationWritesOneEventCarryingItsEntry() {
        Entry entry = inTransaction(() -> ledger.recordAuthorization(authorization)).entry();

        List<OutboxEvent> events = events(merchantId);
        assertThat(events).hasSize(1);
        OutboxEvent event = events.getFirst();
        assertThat(event.eventId()).isEqualTo(entry.id().value());
        assertThat(event.topic()).isEqualTo("ledger.entries");
        assertThat(event.type()).isEqualTo("ledger.entry_recorded");
        assertThat(event.key()).isEqualTo(merchantId);
        assertThat(event.aggregateVersion()).isEqualTo(1);
        assertThat(event.occurredAt()).isEqualTo(NOW);

        JsonNode payload = event.payload();
        assertThat(payload.get("entry_id").asString()).isEqualTo(entry.id().toString());
        assertThat(payload.get("business_key").asString())
                .isEqualTo("payment:" + paymentId + ":authorization");
        assertThat(payload.get("kind").asString()).isEqualTo("AUTHORIZATION");
        assertThat(payload.get("sequence").asLong()).isEqualTo(entry.sequence());
        assertThat(payload.get("expires_at").asString()).isEqualTo("2026-12-20T09:30:00Z");
        assertThat(payload.get("closed_pending_entry").isNull()).isTrue();
        JsonNode lines = payload.get("lines");
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0).get("account_type").asString()).isEqualTo("PSP_CLEARING");
        assertThat(lines.get(0).get("account_owner").asString()).isEqualTo("psp-a");
        assertThat(lines.get(0).get("side").asString()).isEqualTo("DEBIT");
        assertThat(lines.get(0).get("amount").asLong()).isEqualTo(100_000);
        assertThat(lines.get(1).get("account_type").asString()).isEqualTo("UNSETTLED");
        assertThat(lines.get(1).get("account_owner").asString()).isEqualTo(merchantId);
        assertThat(lines.get(1).get("side").asString()).isEqualTo("CREDIT");
    }

    @Test
    void aReplayWritesNoEvent() {
        inTransaction(() -> ledger.recordAuthorization(authorization));

        Recorded replay = inTransaction(() -> ledger.recordAuthorization(authorization));

        assertThat(replay.outcome()).isEqualTo(Recorded.Outcome.ALREADY_POSTED);
        assertThat(events(merchantId)).hasSize(1);
    }

    @Test
    void aVoidThatFindsThePendingEntryAlreadyClosedWritesNoEvent() {
        inTransaction(() -> ledger.recordAuthorization(authorization));
        inTransaction(() -> ledger.recordCapture(capture()));

        Recorded voided = inTransaction(() -> ledger.recordVoid(paymentId));

        assertThat(voided.outcome()).isEqualTo(Recorded.Outcome.PENDING_ENTRY_ALREADY_CLOSED);
        assertThat(events(merchantId)).extracting(OutboxEvent::eventId).hasSize(2);
    }

    @Test
    void aLateCaptureWritesOneEventAndItsReplayNone() {
        Entry authorized = inTransaction(() -> ledger.recordAuthorization(authorization)).entry();
        Entry voided = inTransaction(() -> ledger.recordVoid(paymentId)).entry();

        Recorded late = inTransaction(() -> ledger.recordCapture(capture()));
        Recorded replay = inTransaction(() -> ledger.recordCapture(capture()));

        assertThat(late.outcome()).isEqualTo(Recorded.Outcome.POSTED_AS_LATE_CAPTURE);
        assertThat(replay.outcome()).isEqualTo(Recorded.Outcome.ALREADY_POSTED);
        assertThat(events(merchantId))
                .extracting(OutboxEvent::eventId, OutboxEvent::aggregateVersion)
                .containsExactly(
                        tuple(authorized.id().value(), 1L),
                        tuple(voided.id().value(), 2L),
                        tuple(late.entry().id().value(), 3L));
        JsonNode payload = events(merchantId).getLast().payload();
        assertThat(payload.get("kind").asString()).isEqualTo("CAPTURE");
        assertThat(payload.get("closed_pending_entry").isNull()).isTrue();
        assertThat(payload.get("lines")).hasSize(6);
    }

    @Test
    void aSettlementLinesOwnEntryIsKeyedPlatformAndTheMerchantsPartByMerchant() {
        inTransaction(() -> ledger.recordAuthorization(authorization));
        inTransaction(() -> ledger.recordCapture(capture()));
        String lineId = "line-" + paymentId;

        List<Recorded> settled =
                inTransaction(
                        () ->
                                ledger.recordSettlementLine(
                                        new SettlementLine(
                                                lineId, "psp-a", paymentId, 97_000, CAPTURED_ON)));

        Entry lineEntry = settled.get(0).entry();
        Entry merchantEntry = settled.get(1).entry();
        OutboxEvent lineEvent = outbox.event(lineEntry.id().value()).orElseThrow();
        assertThat(lineEvent.key()).isEqualTo(Account.PLATFORM);
        assertThat(lineEvent.topic()).isEqualTo("ledger.entries");
        assertThat(events(merchantId).getLast().eventId()).isEqualTo(merchantEntry.id().value());
        assertThat(events(merchantId)).hasSize(3);
    }

    static final LocalDate CAPTURED_ON = LocalDate.parse("2026-12-16");

    private Capture capture() {
        return new Capture(
                paymentId,
                merchantId,
                "psp-a",
                100_000,
                4_000,
                3_000,
                CAPTURED_ON,
                new CaptureTerms(2, BigDecimal.ZERO));
    }
}

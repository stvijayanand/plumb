package plumb.ledger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The capture record: each capture's maturity date, reserve percentage and where its money is,
 * fixed when it posts (ADRs 0013 and 0014).
 */
class CaptureRecordTest extends LedgerTestBase {

    @Autowired JdbcTemplate jdbc;

    static final CaptureTerms ESTABLISHED = new CaptureTerms(2, BigDecimal.ZERO);
    static final CaptureTerms NEW_MERCHANT = new CaptureTerms(7, new BigDecimal("10"));

    @Test
    void aCardCaptureStoresItsRecordInUnsettled() {
        String merchantId = openMerchant();
        String paymentId = newPaymentId();
        inTransaction(
                () ->
                        ledger.recordAuthorization(
                                new Authorization(
                                        paymentId,
                                        merchantId,
                                        "psp-a",
                                        100_000,
                                        Instant.parse("2026-12-20T09:00:00Z"))));
        Capture capture = capture(paymentId, merchantId, "2026-12-16", NEW_MERCHANT);

        Entry entry = inTransaction(() -> ledger.recordCapture(capture)).entry();

        assertThat(inTransaction(() -> ledger.capture(paymentId)))
                .contains(
                        new CaptureRecord(
                                paymentId,
                                merchantId,
                                entry.id(),
                                LocalDate.parse("2026-12-16"),
                                LocalDate.parse("2026-12-25"),
                                new BigDecimal("10.00"),
                                CaptureRecord.Location.UNSETTLED,
                                96_000));
    }

    @Test
    void anAchCaptureStoresTheSameRecord() {
        String merchantId = openMerchant();
        String paymentId = newPaymentId();

        Entry entry =
                inTransaction(
                                () ->
                                        ledger.recordAchSucceeded(
                                                capture(paymentId, merchantId, "2026-12-16", ESTABLISHED)))
                        .entry();

        CaptureRecord record = inTransaction(() -> ledger.capture(paymentId)).orElseThrow();
        assertThat(record.captureEntry()).isEqualTo(entry.id());
        assertThat(record.maturityDate()).isEqualTo(LocalDate.parse("2026-12-18"));
        assertThat(record.reservePercentage()).isEqualByComparingTo("0");
        assertThat(record.location()).isEqualTo(CaptureRecord.Location.UNSETTLED);
    }

    @ParameterizedTest(name = "captured {0} (+{1} business days) matures {2}")
    @CsvSource({
        // Wednesday, Thursday and Friday: weekdays count from the capture's own date.
        "2026-12-16, 2, 2026-12-18",
        "2026-12-17, 2, 2026-12-21",
        "2026-12-16, 7, 2026-12-25",
        // Friday, Saturday and Sunday captures share a maturity date.
        "2026-12-18, 2, 2026-12-22",
        "2026-12-19, 2, 2026-12-22",
        "2026-12-20, 2, 2026-12-22",
        "2026-12-18, 7, 2026-12-29",
        "2026-12-19, 7, 2026-12-29",
        "2026-12-20, 7, 2026-12-29",
    })
    void maturityDatesCountBusinessDays(String capturedOn, int delay, String maturityDate) {
        String merchantId = openMerchant();
        String paymentId = newPaymentId();

        inTransaction(
                () ->
                        ledger.recordAchSucceeded(
                                capture(
                                        paymentId,
                                        merchantId,
                                        capturedOn,
                                        new CaptureTerms(delay, BigDecimal.ZERO))));

        assertThat(inTransaction(() -> ledger.capture(paymentId)).orElseThrow().maturityDate())
                .isEqualTo(LocalDate.parse(maturityDate));
    }

    @ParameterizedTest
    @CsvSource({"0", "-1"})
    void aDelayAfterCaptureIsAtLeastOneBusinessDay(int delay) {
        // With no delay a Friday capture would mature on Friday but a weekend one on Monday.
        assertThatThrownBy(() -> new CaptureTerms(delay, BigDecimal.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theTermsAreFixedAtCaptureAndAReplayUnderNewTermsIsAConflict() {
        String merchantId = openMerchant();
        String paymentId = newPaymentId();
        inTransaction(
                () ->
                        ledger.recordAchSucceeded(
                                capture(paymentId, merchantId, "2026-12-16", NEW_MERCHANT)));
        CaptureRecord stored = inTransaction(() -> ledger.capture(paymentId)).orElseThrow();

        // The merchant graduated meanwhile: the retried capture arrives with established terms.
        Capture graduated = capture(paymentId, merchantId, "2026-12-16", ESTABLISHED);
        assertThatThrownBy(() -> inTransaction(() -> ledger.recordAchSucceeded(graduated)))
                .isInstanceOf(EntryConflictException.class);
        Recorded replay =
                inTransaction(
                        () ->
                                ledger.recordAchSucceeded(
                                        capture(paymentId, merchantId, "2026-12-16", NEW_MERCHANT)));

        assertThat(replay.outcome()).isEqualTo(Recorded.Outcome.ALREADY_POSTED);
        assertThat(inTransaction(() -> ledger.capture(paymentId))).contains(stored);
    }

    @Test
    void theAppRoleMayMoveACaptureButNeverChangeItsTerms() {
        String merchantId = openMerchant();
        String paymentId = newPaymentId();
        inTransaction(
                () ->
                        ledger.recordAchSucceeded(
                                capture(paymentId, merchantId, "2026-12-16", NEW_MERCHANT)));

        // The database backstop behind "fixed for life": only location is updatable.
        for (String column : new String[] {"maturity_date", "reserve_percentage", "captured_on"}) {
            assertThatThrownBy(
                            () ->
                                    jdbc.update(
                                            "UPDATE ledger_capture SET "
                                                    + column
                                                    + " = "
                                                    + column
                                                    + " WHERE payment_id = ?",
                                            paymentId))
                    .isInstanceOf(DataAccessException.class)
                    .cause()
                    .isInstanceOfSatisfying(
                            SQLException.class,
                            e -> assertThat(e.getSQLState()).isEqualTo("42501"));
        }
        assertThat(
                        jdbc.update(
                                "UPDATE ledger_capture SET location = location WHERE payment_id = ?",
                                paymentId))
                .isEqualTo(1);
    }

    @Test
    void aPaymentNeverCapturedHasNoCaptureRecord() {
        assertThat(inTransaction(() -> ledger.capture(newPaymentId()))).isEmpty();
    }

    static Capture capture(
            String paymentId, String merchantId, String capturedOn, CaptureTerms terms) {
        return new Capture(
                paymentId,
                merchantId,
                "psp-a",
                100_000,
                4_000,
                3_000,
                LocalDate.parse(capturedOn),
                terms);
    }
}

package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** ADR 0007's rules for a create request whose key is in use: failure-mode rows 1–6. */
class IdempotencyTest extends OrchestratorTestBase {

    @Autowired IdempotencyPurge purge;
    @Autowired DataSource dataSource;

    @Test
    void aDuplicateOfARequestInFlightGets409AtOnceAndLaterTheSavedResponse() throws Exception {
        Merchant merchant = newMerchant("new");
        CountDownLatch inRisk = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        risk.script(
                merchant.id(),
                request -> {
                    inRisk.countDown();
                    awaitLatch(release);
                    return Optional.of(RiskDecision.APPROVE);
                });
        String key = UUID.randomUUID().toString();
        String body = cardPayment(4_000, "card_ok");
        CompletableFuture<Http.Response> first =
                CompletableFuture.supplyAsync(() -> createPayment(merchant, key, body));
        assertThat(inRisk.await(10, TimeUnit.SECONDS)).isTrue();

        long start = System.nanoTime();
        Http.Response duplicate = createPayment(merchant, key, body);
        Duration took = Duration.ofNanos(System.nanoTime() - start);
        release.countDown();

        assertThat(duplicate.status()).isEqualTo(409);
        assertThat(duplicate.string("error")).isEqualTo("request_in_progress");
        assertThat(duplicate.headers().firstValue("Retry-After")).hasValue("1");
        assertThat(took).isLessThan(Duration.ofSeconds(1));
        Http.Response created = first.get(20, TimeUnit.SECONDS);
        assertThat(created.status()).isEqualTo(201);
        Http.Response retried = createPayment(merchant, key, body);
        assertThat(retried.status()).isEqualTo(201);
        assertThat(retried.text()).isEqualTo(created.text());
        assertThat(retried.headers().firstValue("Retry-After")).isEmpty();
    }

    @Test
    void aStallWhileClaimingTheKeyIsARetryable503ThatSavesNothing() {
        Merchant merchant = newMerchant("new");
        String key = UUID.randomUUID().toString();
        String body = cardPayment(4_100, "card_ok");

        DatabaseStall stall = DatabaseStall.onMerchant(merchant.id());
        Http.Response stalled;
        try {
            stalled = createPayment(merchant, key, body);
        } finally {
            stall.end();
        }

        assertThat(stalled.status()).as(stalled.text()).isEqualTo(503);
        assertThat(stalled.string("error")).isEqualTo("service_unavailable");
        assertThat(stalled.headers().firstValue("Retry-After")).hasValue("1");
        assertThat(risk.requests(merchant.id())).isEmpty();
        Http.Response retried = createPayment(merchant, key, body);
        assertThat(retried.status()).as(retried.text()).isEqualTo(201);
    }

    @Test
    void aStallAfterTheKeyIsClaimedReleasesItsLockSoAReplayTakesOverAndResumes() {
        Merchant merchant = newMerchant("new");
        DatabaseStall[] stall = new DatabaseStall[1];
        risk.script(
                merchant.id(),
                request -> {
                    // The first risk call: the payment's row is locked until T2 times out.
                    if (stall[0] == null) {
                        stall[0] = DatabaseStall.onPayment(request.paymentId());
                    }
                    return Optional.of(RiskDecision.APPROVE);
                });
        String key = UUID.randomUUID().toString();
        String body = cardPayment(4_200, "card_ok");

        Http.Response stalled;
        try {
            stalled = createPayment(merchant, key, body);
        } finally {
            stall[0].end();
        }
        Http.Response replay = createPayment(merchant, key, body);

        assertThat(stalled.status()).as(stalled.text()).isEqualTo(503);
        assertThat(stalled.string("error")).isEqualTo("service_unavailable");
        assertThat(stalled.headers().firstValue("Retry-After")).hasValue("1");
        // Not a 409: the stalled request released the lock, well inside its 30 s.
        assertThat(replay.status()).as(replay.text()).isEqualTo(201);
        String attemptId = replay.at("attempts").get(0).path("id").asString();
        assertThat(risk.requests(merchant.id()))
                .extracting(r -> r.attemptId().toString())
                .containsExactly(attemptId, attemptId);
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).startsWith("authorized");
        assertThat(createPayment(merchant, key, body).text()).isEqualTo(replay.text());
    }

    @Test
    void aCreateReplayedAfterItsRecordIsPurgedGets409WithThePaymentId() {
        Merchant merchant = newMerchant("new");
        // Scripted, so the stub records the merchant's risk requests.
        risk.script(merchant.id(), request -> Optional.of(RiskDecision.APPROVE));
        String key = UUID.randomUUID().toString();
        String body = cardPayment(4_300, "card_ok");
        Http.Response first = createPayment(merchant, key, body);
        String paymentId = first.string("id");
        Instant now = Instant.now();

        purge.purge(now.plus(Duration.ofDays(6)));
        Http.Response withinSevenDays = createPayment(merchant, key, body);
        purge.purge(now.plus(Duration.ofDays(7)).plus(Duration.ofMinutes(1)));
        Http.Response afterSevenDays = createPayment(merchant, key, body);
        Http.Response withAnotherBody = createPayment(merchant, key, cardPayment(9_900, "card_ok"));

        assertThat(withinSevenDays.text()).isEqualTo(first.text());
        assertThat(afterSevenDays.status()).as(afterSevenDays.text()).isEqualTo(409);
        assertThat(afterSevenDays.string("error")).isEqualTo("idempotency_key_expired");
        assertThat(afterSevenDays.string("paymentId")).isEqualTo(paymentId);
        assertThat(afterSevenDays.headers().firstValue("Retry-After")).isEmpty();
        assertThat(withAnotherBody.status()).isEqualTo(409);
        assertThat(withAnotherBody.string("paymentId")).isEqualTo(paymentId);
        // Never a second payment, and the payment itself is untouched.
        assertThat(getPayment(merchant, paymentId).status()).isEqualTo(200);
        assertThat(risk.requests(merchant.id())).hasSize(1);
    }

    @Test
    void aRequestThatWaitsTooLongForADatabaseConnectionIsARetryable503() throws SQLException {
        Merchant merchant = newMerchant("new");
        String key = UUID.randomUUID().toString();
        String body = cardPayment(4_400, "card_ok");
        HikariDataSource pool = (HikariDataSource) dataSource;
        List<Connection> held = new ArrayList<>();
        Http.Response stalled;
        long start = System.nanoTime();
        try {
            for (int i = 0; i < pool.getMaximumPoolSize(); i++) {
                held.add(pool.getConnection());
            }
            start = System.nanoTime();
            stalled = createPayment(merchant, key, body);
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
        Duration took = Duration.ofNanos(System.nanoTime() - start);

        assertThat(stalled.status()).as(stalled.text()).isEqualTo(503);
        assertThat(stalled.string("error")).isEqualTo("service_unavailable");
        assertThat(stalled.headers().firstValue("Retry-After")).hasValue("1");
        assertThat(took).isLessThan(Duration.ofSeconds(5));
        assertThat(createPayment(merchant, key, body).status()).isEqualTo(201);
    }

    @Test
    void theOrchestratorsConnectionsCarryThePostgresSafetyTimeouts() throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            assertThat(setting(statement, "lock_timeout")).isEqualTo("2s");
            assertThat(setting(statement, "statement_timeout")).isEqualTo("5s");
        }
        assertThat(((HikariDataSource) dataSource).getConnectionTimeout()).isEqualTo(1_000);
    }

    private static String setting(Statement statement, String name) throws SQLException {
        try (ResultSet row = statement.executeQuery("SHOW " + name)) {
            row.next();
            return row.getString(1);
        }
    }

    static void awaitLatch(CountDownLatch latch) {
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                throw new IllegalStateException("latch never released");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}

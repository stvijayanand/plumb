package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Phase 2 gate evidence at the API (failure-mode row 1): N parallel {@code POST /payments} with one
 * idempotency key give one payment, one PSP authorize, one pending entry and, after the capture
 * worker, one capture entry.
 */
class ConcurrentCreatesTest extends OrchestratorTestBase {

    private static final int REQUESTS = 8;

    @Test
    void parallelCreatesWithOneKeyGiveOnePaymentOneAuthorizeAndOneOfEachLedgerEntry() throws Exception {
        Merchant merchant = newMerchant("new");
        // A slow risk call keeps the first request in flight while the others arrive.
        risk.script(
                merchant.id(),
                request -> {
                    sleep(300);
                    return Optional.of(RiskDecision.APPROVE);
                });
        String key = UUID.randomUUID().toString();
        String body = cardPayment(50_000, "card_ok");

        List<Http.Response> responses = new ArrayList<>();
        CyclicBarrier start = new CyclicBarrier(REQUESTS);
        try (ExecutorService threads = Executors.newFixedThreadPool(REQUESTS)) {
            List<Future<Http.Response>> sent = new ArrayList<>();
            for (int i = 0; i < REQUESTS; i++) {
                sent.add(
                        threads.submit(
                                () -> {
                                    start.await(10, TimeUnit.SECONDS);
                                    return createPayment(merchant, key, body);
                                }));
            }
            for (Future<Http.Response> response : sent) {
                responses.add(response.get(30, TimeUnit.SECONDS));
            }
        }

        List<Http.Response> created = responses.stream().filter(r -> r.status() == 201).toList();
        List<Http.Response> inProgress = responses.stream().filter(r -> r.status() == 409).toList();
        // A request that arrives after the first completed gets its saved response, also a 201.
        assertThat(created).isNotEmpty().extracting(Http.Response::text).containsOnly(created.getFirst().text());
        assertThat(created.size() + inProgress.size()).isEqualTo(REQUESTS);
        assertThat(inProgress).isNotEmpty();
        assertThat(inProgress)
                .allSatisfy(
                        r -> {
                            assertThat(r.string("error")).isEqualTo("request_in_progress");
                            assertThat(r.headers().firstValue("Retry-After")).hasValue("1");
                        });
        Http.Response first = created.getFirst();
        String paymentId = first.string("id");
        String attemptId = first.at("attempts").get(0).path("id").asString();
        assertThat(risk.requests(merchant.id())).hasSize(1);

        awaitState(merchant, paymentId, "captured");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "captured");
        assertThat(ledgerEvents(merchant.id()))
                .extracting(e -> e.payload().path("kind").asString())
                .containsExactly("AUTHORIZATION", "CAPTURE");
        // Every retry now gets the one saved response.
        assertThat(createPayment(merchant, key, body).text()).isEqualTo(first.text());
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}

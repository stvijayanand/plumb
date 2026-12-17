package plumb.orchestrator;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * A request that outlives its idempotency lock (ADR 0007): a replay takes the key over without
 * any release and resumes the payment, and the first request, when it carries on, answers with the
 * response the replay saved. The lock is 1 s here instead of 30 s so the test needn't wait.
 *
 * <p>Its application context is its own, and is closed after it, so that no second capture worker
 * stays running beside the shared context's: tests that pause the worker pause the only one.
 */
@DirtiesContext
@TestPropertySource(properties = "plumb.orchestrator.idempotency.lock-duration=1s")
class LockExpiryTest extends OrchestratorTestBase {

    @Test
    void aReplayAfterTheLockRunsOutTakesOverAndTheFirstRequestAnswersWithWhatItSaved()
            throws Exception {
        Merchant merchant = newMerchant("new");
        CountDownLatch inRisk = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        risk.script(
                merchant.id(),
                request -> {
                    // Only the first request hangs, holding no lock but its key's.
                    if (calls.incrementAndGet() == 1) {
                        inRisk.countDown();
                        IdempotencyTest.awaitLatch(release);
                    }
                    return Optional.of(RiskDecision.APPROVE);
                });
        String key = UUID.randomUUID().toString();
        String body = cardPayment(4_500, "card_ok");
        CompletableFuture<Http.Response> first =
                CompletableFuture.supplyAsync(() -> createPayment(merchant, key, body));
        assertThat(inRisk.await(10, TimeUnit.SECONDS)).isTrue();

        // While the lock is live, a duplicate is told the request is in progress.
        assertThat(createPayment(merchant, key, body).status()).isEqualTo(409);
        Http.Response replay =
                await(
                        () -> createPayment(merchant, key, body),
                        r -> r.status() != 409,
                        "the first request's lock to run out");
        release.countDown();
        Http.Response firstAnswer = first.get(20, TimeUnit.SECONDS);

        assertThat(replay.status()).as(replay.text()).isEqualTo(201);
        assertThat(firstAnswer.text()).isEqualTo(replay.text());
        String attemptId = replay.at("attempts").get(0).path("id").asString();
        assertThat(risk.requests(merchant.id()))
                .extracting(r -> r.attemptId().toString())
                .containsExactly(attemptId, attemptId);
        awaitState(merchant, replay.string("id"), "captured");
        assertThat(Simulators.PSP_A.admin().factTypes(attemptId)).containsExactly("authorized", "captured");
    }
}

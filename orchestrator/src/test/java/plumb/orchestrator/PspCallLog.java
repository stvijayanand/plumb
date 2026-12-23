package plumb.orchestrator;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * The orchestrator's PSP calls, for tests: every call it sends, with its PSP key, and failures a
 * test injects on the orchestrator's side of the network, where the simulator can't reach: a crash
 * just before a call is sent, or an answer the PSP never gave. Like the risk stub, which records
 * the attempt ids it was asked about, it records the PSP keys sent, so a test can show that no path
 * sends a new one; payment state is still read back through the API.
 *
 * <p>It wraps the real {@link SimulatorPspGateway}: a call with no fault scripted goes to the
 * simulator unchanged.
 */
final class PspCallLog implements PspGateway {

    /**
     * One call: its operation ({@code authorize}, {@code capture}, {@code void}, {@code submit},
     * {@code cancel}, {@code refund}, {@code query}, {@code query refund}), its attempt, its amount
     * (0 where it has none) and its PSP key (null for a query, which has none). A refund call's
     * attempt is the one the refund is against; a refund query's is the refund id. {@code psp} is
     * the PSP it is sent to.
     */
    record Call(String operation, String attemptId, long amount, String pspKey, String psp) {}

    /** A call and what the orchestrator got back for it, after how long. */
    record Answered(Call call, PspResult result, Duration took) {}

    /** A fault: for calls matching {@code when}, the answer {@code answer} gives instead. */
    private record Fault(Predicate<Call> when, Function<Call, PspResult> answer) {}

    /** An action run once the PSP has answered a call matching {@code when}. */
    private record AfterCall(Predicate<Call> when, Consumer<Call> action) {}

    /** The test's decorator, the one {@link PspGateway} the orchestrator sees. */
    @TestConfiguration(proxyBeanMethods = false)
    static class Config {

        @Bean
        @Primary
        PspCallLog pspCallLog(SimulatorPspGateway simulator) {
            return new PspCallLog(simulator);
        }
    }

    private final PspGateway delegate;
    private final List<Call> calls = new CopyOnWriteArrayList<>();
    private final List<Answered> answers = new CopyOnWriteArrayList<>();
    private final List<Fault> faults = new CopyOnWriteArrayList<>();
    private final List<AfterCall> afterwards = new CopyOnWriteArrayList<>();

    PspCallLog(PspGateway delegate) {
        this.delegate = delegate;
    }

    /**
     * For calls matching {@code when}, answers what {@code answer} gives, or throws what it throws,
     * instead of calling the PSP, until {@link #clearFaults}.
     */
    void fault(Predicate<Call> when, Function<Call, PspResult> answer) {
        faults.add(new Fault(when, answer));
    }

    /** Crashes the orchestrator just before the first call matching {@code when}: the PSP never sees it. */
    void crashBefore(Predicate<Call> when) {
        AtomicBoolean crashed = new AtomicBoolean();
        fault(
                call -> when.test(call) && !crashed.get(),
                call -> {
                    crashed.set(true);
                    throw new IllegalStateException("simulated crash before " + call);
                });
    }

    /**
     * Runs {@code action} once the PSP has answered a call matching {@code when}, before the
     * orchestrator sees the answer: to stall Postgres after the PSP call, say.
     */
    void afterCall(Predicate<Call> when, Consumer<Call> action) {
        afterwards.add(new AfterCall(when, action));
    }

    void clearFaults() {
        faults.clear();
        afterwards.clear();
    }

    /** Every call sent for the attempt so far, in order, faulted ones included. */
    List<Call> calls(String attemptId) {
        return calls.stream().filter(c -> c.attemptId().equals(attemptId)).toList();
    }

    /** Every call for the attempt that got an answer (none for one that threw), in order. */
    List<Answered> answers(String attemptId) {
        return answers.stream().filter(a -> a.call().attemptId().equals(attemptId)).toList();
    }

    @Override
    public PspResult authorize(String psp, String attemptId, long amount, String cardToken, boolean authenticate) {
        return call(
                new Call("authorize", attemptId, amount, PspKey.of(attemptId, "authorize").value(), psp),
                () -> delegate.authorize(psp, attemptId, amount, cardToken, authenticate));
    }

    @Override
    public PspResult capture(String psp, String attemptId, long amount) {
        return call(
                new Call("capture", attemptId, amount, PspKey.of(attemptId, "capture").value(), psp),
                () -> delegate.capture(psp, attemptId, amount));
    }

    @Override
    public PspResult voidAuthorization(String psp, String attemptId) {
        return call(
                new Call("void", attemptId, 0, PspKey.of(attemptId, "void").value(), psp),
                () -> delegate.voidAuthorization(psp, attemptId));
    }

    @Override
    public PspResult submitAch(String psp, String attemptId, long amount, String bankAccountToken) {
        return call(
                new Call("submit", attemptId, amount, PspKey.of(attemptId, "submit").value(), psp),
                () -> delegate.submitAch(psp, attemptId, amount, bankAccountToken));
    }

    @Override
    public PspResult cancelAch(String psp, String attemptId) {
        return call(
                new Call("cancel", attemptId, 0, PspKey.of(attemptId, "cancel").value(), psp),
                () -> delegate.cancelAch(psp, attemptId));
    }

    @Override
    public PspResult refund(String psp, String refundId, String attemptId, long amount) {
        return call(
                new Call("refund", attemptId, amount, PspKey.refund(refundId).value(), psp),
                () -> delegate.refund(psp, refundId, attemptId, amount));
    }

    @Override
    public PspResult queryRefund(String psp, String refundId) {
        return call(new Call("query refund", refundId, 0, null, psp), () -> delegate.queryRefund(psp, refundId));
    }

    @Override
    public PspResult queryPayment(String psp, String attemptId) {
        return call(new Call("query", attemptId, 0, null, psp), () -> delegate.queryPayment(psp, attemptId));
    }

    private PspResult call(Call call, Supplier<PspResult> real) {
        calls.add(call);
        Optional<Fault> fault = faults.stream().filter(f -> f.when().test(call)).findFirst();
        long sent = System.nanoTime();
        PspResult result = fault.isPresent() ? fault.get().answer().apply(call) : real.get();
        answers.add(new Answered(call, result, Duration.ofNanos(System.nanoTime() - sent)));
        afterwards.stream().filter(a -> a.when().test(call)).forEach(a -> a.action().accept(call));
        return result;
    }
}

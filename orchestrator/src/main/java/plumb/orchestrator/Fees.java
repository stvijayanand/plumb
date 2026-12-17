package plumb.orchestrator;

import java.math.BigDecimal;
import java.math.RoundingMode;
import org.springframework.stereotype.Component;

/**
 * The platform fee and the PSP fee on a capture, from the configured schedules (spec #91): a
 * percentage of the captured amount, rounded half up to the cent.
 */
@Component
class Fees {

    private final OrchestratorProperties.Fees schedules;

    Fees(OrchestratorProperties properties) {
        this.schedules = properties.fees();
    }

    long platformFee(Method method, long amount) {
        return percentageOf(schedules.platformPercentage(method), amount);
    }

    long pspFee(String psp, Method method, long amount) {
        return percentageOf(schedules.pspPercentage(psp, method), amount);
    }

    private static long percentageOf(BigDecimal percentage, long amount) {
        return BigDecimal.valueOf(amount)
                .multiply(percentage)
                .divide(BigDecimal.valueOf(100), 0, RoundingMode.HALF_UP)
                .longValueExact();
    }
}

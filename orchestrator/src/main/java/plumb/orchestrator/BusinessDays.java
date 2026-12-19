package plumb.orchestrator;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;

/** Plumb's business days: Monday to Friday, UTC, with no holidays (ADR 0013). */
final class BusinessDays {

    private BusinessDays() {}

    static boolean isBusinessDay(LocalDate day) {
        return day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY;
    }

    /**
     * {@code days} business days after {@code from}, at the same time of day: each day counted is
     * the next business day. Friday 15:00 plus one is Monday 15:00, and so is Saturday 15:00 plus
     * one.
     */
    static Instant plus(Instant from, int days) {
        ZonedDateTime at = from.atZone(ZoneOffset.UTC);
        for (int counted = 0; counted < days; ) {
            at = at.plusDays(1);
            if (isBusinessDay(at.toLocalDate())) {
                counted++;
            }
        }
        return at.toInstant();
    }
}

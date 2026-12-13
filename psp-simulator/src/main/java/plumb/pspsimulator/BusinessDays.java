package plumb.pspsimulator;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * Plumb's calendar (glossary, "Business day"): weekdays, no holidays, in UTC on the simulated
 * clock. Something that happens at a weekend belongs to the start of the following Monday.
 */
final class BusinessDays {

    private BusinessDays() {}

    /** The business day {@code instant} belongs to. */
    static LocalDate of(Instant instant) {
        LocalDate date = LocalDate.ofInstant(instant, ZoneOffset.UTC);
        while (isWeekend(date)) {
            date = date.plusDays(1);
        }
        return date;
    }

    /** The end of the business day {@code instant} belongs to: midnight after it. */
    static Instant endOf(Instant instant) {
        return of(instant).plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    /**
     * {@code n} whole business days after {@code instant}, at the same time of day: Monday 15:00
     * plus 2 is Wednesday 15:00, Friday 15:00 plus 2 is Tuesday 15:00. A weekend instant counts
     * from the start of the following Monday.
     */
    static Instant plus(Instant instant, int n) {
        LocalDateTime start = LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
        if (isWeekend(start.toLocalDate())) {
            start = of(instant).atStartOfDay();
        }
        LocalDate date = start.toLocalDate();
        for (int i = 0; i < n; i++) {
            date = date.plusDays(1);
            while (isWeekend(date)) {
                date = date.plusDays(1);
            }
        }
        return date.atTime(start.toLocalTime()).toInstant(ZoneOffset.UTC);
    }

    private static boolean isWeekend(LocalDate date) {
        return date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY;
    }
}

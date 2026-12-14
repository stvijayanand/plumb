package plumb.ledger;

import java.time.DayOfWeek;
import java.time.LocalDate;

/**
 * Plumb's business-day calendar: weekdays, Monday to Friday, with no holidays (ADR 0013).
 */
final class BusinessDays {

    private BusinessDays() {}

    /**
     * A capture's maturity date: its date plus the delay in business days (ADR 0014). A weekend
     * capture counts from the next Monday, so Friday, Saturday and Sunday captures share a maturity
     * date: Tuesday for an established merchant's two days. With no delay, a weekday capture
     * matures the same day and a weekend one on Monday.
     */
    static LocalDate maturityDate(LocalDate capturedOn, int delay) {
        LocalDate date = capturedOn;
        for (int counted = 0; counted < delay; ) {
            date = date.plusDays(1);
            if (isBusinessDay(date)) {
                counted++;
            }
        }
        while (!isBusinessDay(date)) {
            date = date.plusDays(1);
        }
        return date;
    }

    static boolean isBusinessDay(LocalDate date) {
        DayOfWeek day = date.getDayOfWeek();
        return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY;
    }
}

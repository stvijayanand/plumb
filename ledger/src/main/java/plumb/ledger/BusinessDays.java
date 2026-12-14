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
     * date: Tuesday for an established merchant's two days. The delay is at least one day
     * (CaptureTerms), so the date found is always a business day.
     */
    static LocalDate maturityDate(LocalDate capturedOn, int delay) {
        LocalDate date = capturedOn;
        for (int counted = 0; counted < delay; ) {
            date = date.plusDays(1);
            if (isBusinessDay(date)) {
                counted++;
            }
        }
        return date;
    }

    static boolean isBusinessDay(LocalDate date) {
        DayOfWeek day = date.getDayOfWeek();
        return day != DayOfWeek.SATURDAY && day != DayOfWeek.SUNDAY;
    }
}

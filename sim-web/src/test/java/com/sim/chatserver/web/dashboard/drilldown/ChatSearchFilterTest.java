package com.sim.chatserver.web.dashboard.drilldown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class ChatSearchFilterTest {
    @Test
    void calendarDatesIncludeTheEntireEndDayInUtc() {
        var filter = ChatSearchFilter.parse("2026-12-01", "2026-12-02", "", "", "");
        assertEquals(Instant.parse("2026-12-01T00:00:00Z"), filter.from());
        assertEquals(Instant.parse("2026-12-03T00:00:00Z"), filter.until());
    }

    @Test
    void missingInvalidAndReversedDatesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> ChatSearchFilter.parse("", "2026-12-01", "", "", ""));
        assertThrows(IllegalArgumentException.class, () -> ChatSearchFilter.parse("2026-02-30", "2026-12-01", "", "", ""));
        assertThrows(IllegalArgumentException.class, () -> ChatSearchFilter.parse("2026-12-02", "2026-12-01", "", "", ""));
    }

    @Test
    void optionalFiltersAreLiteralBoundedValues() {
        var filter = ChatSearchFilter.parse("2026-12-01", "2026-12-01", " tool ", "session_%'", "widget");
        assertEquals("tool", filter.term());
        assertEquals("session_%'", filter.session());
        assertEquals("widget", filter.widget());
        assertThrows(IllegalArgumentException.class, () -> ChatSearchFilter.parse("2026-12-01", "2026-12-01", "a".repeat(513), "", ""));
    }
}
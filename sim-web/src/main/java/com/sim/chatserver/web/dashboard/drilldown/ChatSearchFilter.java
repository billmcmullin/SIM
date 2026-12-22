package com.sim.chatserver.web.dashboard.drilldown;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

record ChatSearchFilter(Instant from, Instant until, String term, String session, String widget) {
    private static final String EMPTY = "";
    private static final String INVALID_RANGE = "Invalid date range";
    private static final String INVALID_DATES = "Use valid start and end dates (YYYY-MM-DD)";
    private static final String INVALID_FILTER = "Invalid chat filter";

    static ChatSearchFilter parse(String start, String end, String term, String session, String widget) {
        try {
            LocalDate first = LocalDate.parse(start == null ? EMPTY : start);
            LocalDate last = LocalDate.parse(end == null ? EMPTY : end);
            if (first.isAfter(last) || first.getYear() < 1 || last.getYear() > 9999) throw new IllegalArgumentException(INVALID_RANGE);
            return new ChatSearchFilter(first.atStartOfDay(ZoneOffset.UTC).toInstant(),
                    last.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(), value(term), value(session), value(widget));
        } catch (DateTimeException failure) {
            throw new IllegalArgumentException(INVALID_DATES);
        }
    }

    private static String value(String input) {
        String value = input == null ? EMPTY : input.strip();
        if (value.length() > 512 || value.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException(INVALID_FILTER);
        return value;
    }
}
package com.sim.chatserver.web.dashboard.drilldown;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class ChatSearchQueryServiceTest {
    @Test
    void csvPreservesQuotesNewlinesUnicodeAndNulls() {
        assertEquals("\"a,\"\"b\"\"\r\nc\"", ChatSearchQueryService.csvCell("a,\"b\"\r\nc"));
        assertEquals("\"\"", ChatSearchQueryService.csvCell(null));
        assertEquals("\"caf\u00e9\"", ChatSearchQueryService.csvCell("caf\u00e9"));
    }

    @Test
    void spreadsheetFormulasIncludingLeadingWhitespaceAreNeutralized() {
        for (String value : List.of("=SUM(1,2)", "+cmd", "-cmd", "@cmd", " \t=cmd", "\r\n+cmd", "\ufeff=cmd")) {
            assertEquals('"' + "'" + value.replace("\"", "\"\"") + '"', ChatSearchQueryService.csvCell(value));
        }
    }

    @Test
    void unknownTermsAndInvalidPagesFailBeforeOpeningStorage() {
        var dataSource = mock(DataSource.class);
        var service = new ChatSearchQueryService(dataSource, List.of());
        var filter = ChatSearchFilter.parse("2026-12-01", "2026-12-01", "unknown", "", "");
        assertThrows(IllegalArgumentException.class, () -> service.search(filter, 1));
        assertThrows(IllegalArgumentException.class, () -> service.search(filter, 0));
        assertThrows(IllegalArgumentException.class, () -> service.search(filter, Integer.MAX_VALUE));
        verifyNoInteractions(dataSource);
    }

    @Test
    void cleanupPreservesOriginalFailureAndDiscardsUncertainConnection() throws Exception {
        var source = mock(DataSource.class);
        var connection = mock(java.sql.Connection.class);
        org.mockito.Mockito.when(source.getConnection()).thenReturn(connection);
        org.mockito.Mockito.when(connection.getAutoCommit()).thenReturn(true);
        var original = new java.sql.SQLException("original synthetic query failure");
        org.mockito.Mockito.when(connection.prepareStatement(org.mockito.ArgumentMatchers.anyString())).thenThrow(original);
        org.mockito.Mockito.doThrow(new java.sql.SQLException("synthetic rollback failure")).when(connection).rollback();
        var service = new ChatSearchQueryService(source, List.of());
        var filter = ChatSearchFilter.parse("2026-12-01", "2026-12-01", "", "", "");
        var failure = assertThrows(java.sql.SQLException.class, () -> service.search(filter, 1));
        org.junit.jupiter.api.Assertions.assertSame(original, failure);
        assertEquals(1, failure.getSuppressed().length);
        org.mockito.Mockito.verify(connection).abort(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(connection, org.mockito.Mockito.never()).setAutoCommit(true);
    }

}
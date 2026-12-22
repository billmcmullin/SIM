package com.sim.chatserver.service.identity;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class PublicCaptureReceiptRegistryTest {
    private final DataSource dataSource = mock(DataSource.class);
    private final PublicInteractionService.Site site = new PublicInteractionService.Site("site", "https://site.example.test",
            new ScopedIdentity.Grant("a".repeat(64), "embed", "customer"), Set.of(), Duration.ofDays(1),
            new PublicInteractionService.Limits(4096, Duration.ofMinutes(1), 10, 5, 5, 10));
    private final ScopedIdentity.Access backend = new ScopedIdentity.Access("backend", "customer", ScopedIdentity.Role.INTEGRATION);

    @Test
    void disabledRegistryDoesNotOpenStorage() {
        var registry = new PublicCaptureReceiptRegistry(dataSource, PublicInteractionService.Policy.disabled(), Clock.systemUTC());
        assertThrows(SecurityException.class, () -> registry.register(backend, site.id()));
        assertThrows(SecurityException.class, () -> registry.issue(backend, site.id(), request()));
        assertThrows(SecurityException.class, () -> registry.revoke(backend, site.id(), UUID.randomUUID()));
        assertThrows(SecurityException.class, () -> registry.authorize(input()));
        verifyNoInteractions(dataSource);
    }

    @Test
    void onlyMatchingIntegrationBackendCanAllocateIssueOrRevoke() {
        var registry = registry();
        for (var role : Set.of(ScopedIdentity.Role.ADMIN, ScopedIdentity.Role.ANALYST)) {
            var denied = new ScopedIdentity.Access("actor", "customer", role);
            assertThrows(SecurityException.class, () -> registry.register(denied, site.id()));
            assertThrows(SecurityException.class, () -> registry.issue(denied, site.id(), request()));
            assertThrows(SecurityException.class, () -> registry.revoke(denied, site.id(), UUID.randomUUID()));
        }
        assertThrows(SecurityException.class, () -> registry.register(
                new ScopedIdentity.Access("actor", "other", ScopedIdentity.Role.INTEGRATION), site.id()));
        assertThrows(SecurityException.class, () -> registry.register(null, site.id()));
        assertThrows(SecurityException.class, () -> registry.register(backend, "unknown"));
        verifyNoInteractions(dataSource);
    }

    @Test
    void malformedOrCrossSourceVerificationFailsBeforeStorage() {
        var registry = registry();
        var original = input();
        assertThrows(SecurityException.class, () -> registry.authorize(null));
        assertThrows(SecurityException.class, () -> registry.authorize(original));
        var wrongOrigin = new PublicInteractionService.ConsentInput(site.id(), "https://other.example.test", site.grant(),
                original.eventId(), original.visitorId(), original.sessionId(), original.digest(), "a".repeat(43), Instant.now());
        assertThrows(SecurityException.class, () -> registry.authorize(wrongOrigin));
        assertThrows(SecurityException.class, () -> registry.issue(backend, site.id(), null));
        assertThrows(SecurityException.class, () -> registry.revoke(backend, site.id(), null));
        verifyNoInteractions(dataSource);
    }

    @Test
    void representationsDoNotExposeVisitorOrAuthority() {
        var visitor = new PublicCaptureReceiptRegistry.Visitor(UUID.randomUUID(), Instant.EPOCH, Instant.EPOCH.plusSeconds(1));
        assertTrue(visitor.toString().contains("redacted"));
        assertTrue(registry().toString().contains("redacted"));
        assertThrows(SecurityException.class, () -> registry().permits(input()));
        verifyNoInteractions(dataSource);
    }

    @Test
    void storageFailureIsSanitizedAndAnEnlistedTransactionIsNotCommitted() throws Exception {
        when(dataSource.getConnection()).thenThrow(new SQLException("private-storage-detail"));
        var failure = assertThrows(SQLException.class, () -> registry().register(backend, site.id()));
        org.junit.jupiter.api.Assertions.assertEquals("Capture receipt storage unavailable", failure.getMessage());
        org.junit.jupiter.api.Assertions.assertNull(failure.getCause());
        var connection = mock(Connection.class);
        org.mockito.Mockito.doReturn(connection).when(dataSource).getConnection();
        when(connection.getAutoCommit()).thenReturn(false);
        assertThrows(SecurityException.class, () -> registry().register(backend, site.id()));
        verify(connection, never()).commit();
        verify(connection, never()).rollback();
        verify(connection, never()).setAutoCommit(true);
        verify(connection, never()).setAutoCommit(false);
    }

    @Test
    void failedRollbackDiscardsConnectionWithoutEnablingAutoCommit() throws Exception {
        var connection = mock(Connection.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getAutoCommit()).thenReturn(true);
        when(connection.prepareStatement(org.mockito.ArgumentMatchers.anyString())).thenThrow(new SQLException("private-query-detail"));
        org.mockito.Mockito.doThrow(new SQLException("private-rollback-detail")).when(connection).rollback();
        var failure = assertThrows(SQLException.class, () -> registry().register(backend, site.id()));
        org.junit.jupiter.api.Assertions.assertEquals("Capture receipt storage unavailable", failure.getMessage());
        verify(connection).abort(org.mockito.ArgumentMatchers.any());
        verify(connection, never()).setAutoCommit(true);
    }

    @Test
    void visitorRecordRejectsInvalidAndOverlongLifetimes() {
        UUID id = UUID.randomUUID();
        Instant issued = Instant.EPOCH;
        assertThrows(IllegalArgumentException.class, () -> new PublicCaptureReceiptRegistry.Visitor(id, issued, issued));
        assertThrows(IllegalArgumentException.class, () -> new PublicCaptureReceiptRegistry.Visitor(id, issued, issued.minusSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new PublicCaptureReceiptRegistry.Visitor(id, issued, issued.plus(Duration.ofDays(180)).plusSeconds(1)));
        assertThrows(IllegalArgumentException.class, () -> new PublicCaptureReceiptRegistry.Visitor(new UUID(0, 0), issued, issued.plusSeconds(1)));
    }

    @Test
    void atomicCaptureRejectsMismatchedDatasourceBeforeOpeningEitherDatabase() {
        var other = mock(DataSource.class);
        var request = request();
        var input = new PublicInteractionService.ConsentInput(site.id(), site.origin(), site.grant(), request.eventId(),
                request.visitorId(), request.sessionId(), "b".repeat(64), "a".repeat(43), Instant.now());
        assertThrows(SecurityException.class, () -> registry().capture(other, input,
                (connection, approval) -> { throw new AssertionError("Mismatched storage must never be used"); }));
        verifyNoInteractions(dataSource, other);
    }

    private PublicCaptureReceiptRegistry registry() {
        return new PublicCaptureReceiptRegistry(dataSource, new PublicInteractionService.Policy(true, Map.of(site.id(), site)), Clock.systemUTC());
    }

    private PublicInteractionService.Request request() {
        return new PublicInteractionService.Request(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "placeholder", Map.of());
    }

    private PublicInteractionService.ConsentInput input() {
        var request = request();
        return new PublicInteractionService.ConsentInput(site.id(), site.origin(), site.grant(), request.eventId(),
                request.visitorId(), request.sessionId(), "b".repeat(64), request.consentReceipt(), Instant.now());
    }
}
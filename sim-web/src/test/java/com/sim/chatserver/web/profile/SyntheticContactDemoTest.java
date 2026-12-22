package com.sim.chatserver.web.profile;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.jsoup.Jsoup;
import org.junit.jupiter.api.Test;

class SyntheticContactDemoTest {
    private static final String DATABASE = "sim_contact_demo_" + "a".repeat(32);

    @Test void configurationIsDefaultOffAndRejectsOtherDatabases() {
        assertNull(SyntheticContactDemo.configuration(null, null));
        assertNull(SyntheticContactDemo.configuration("off", DATABASE));
        assertThrows(IllegalArgumentException.class, () -> SyntheticContactDemo.configuration(null, DATABASE));
        assertThrows(IllegalArgumentException.class, () -> SyntheticContactDemo.configuration("on", DATABASE));
        assertThrows(IllegalArgumentException.class, () -> SyntheticContactDemo.configuration("synthetic-only", "chat"));
        assertEquals("sim_contact_" + "a".repeat(32), SyntheticContactDemo.configuration("synthetic-only", DATABASE).schema());
    }

    @Test void startupRejectsTheApplicationDatabaseBeforeDdl() throws Exception {
        var database = mock(DataSource.class); var connection = mock(Connection.class);
        var statement = mock(PreparedStatement.class); var rows = mock(ResultSet.class);
        when(database.getConnection()).thenReturn(connection); when(connection.prepareStatement(anyString())).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(rows); when(rows.next()).thenReturn(true); when(rows.getString(1)).thenReturn("chat");
        assertThrows(SecurityException.class, () -> SyntheticContactDemo.start(database, new SyntheticContactDemo.Configuration(DATABASE), Clock.systemUTC()));
        verify(connection, times(1)).prepareStatement(anyString());
    }

    @Test void onlyAdminsReceiveFixedReadonlyFieldsAndGrantsDoNotRenew() throws Exception {
        var fixture = new Fixture();
        fixture.attributes.put("role", "USER");
        assertThrows(SecurityException.class, () -> fixture.demo.render(fixture.request));
        verifyNoInteractions(fixture.store);
        fixture.attributes.put("role", "ADMIN");
        var document = Jsoup.parse(fixture.demo.render(fixture.request));
        var authorization = fixture.attributes.get(ContactIntakeServlet.AUTHORIZATION_ATTRIBUTE);
        assertEquals("sandbox.visitor@example.test", document.selectFirst("[name=work_email]").val());
        assertEquals(3, document.select("[data-contact-field][readonly]").size());
        assertNull(document.selectFirst("[name=marketing_opt_in]"));
        fixture.clock.now = fixture.clock.now.plusSeconds(599);
        fixture.demo.render(fixture.request);
        assertSame(authorization, fixture.attributes.get(ContactIntakeServlet.AUTHORIZATION_ATTRIBUTE));
        fixture.clock.now = fixture.clock.now.plusSeconds(1);
        assertThrows(SecurityException.class, () -> fixture.demo.render(fixture.request));
        assertThrows(SecurityException.class, () -> fixture.demo.render(fixture.request));
    }

    @Test void guardsRejectChangedValuesMarketingRoleAndSessionChanges() throws Exception {
        var fixture = new Fixture(); fixture.demo.render(fixture.request);
        var authorization = (ContactIntakeServlet.Authorization) fixture.attributes.get(ContactIntakeServlet.AUTHORIZATION_ATTRIBUTE);
        var valid = new ContactIntakeService.Request(UUID.randomUUID(), SyntheticContactDemo.FIELDS, true, false, false, "challenge-only");
        fixture.demo.binding().submissionGuard().check(fixture.request, authorization, valid);
        var changed = new ContactIntakeService.Request(UUID.randomUUID(), Map.of("work_email", "real@example.test"), true, false, false, "challenge-only");
        assertThrows(SecurityException.class, () -> fixture.demo.binding().submissionGuard().check(fixture.request, authorization, changed));
        var marketing = new ContactIntakeService.Request(UUID.randomUUID(), SyntheticContactDemo.FIELDS, true, true, false, "challenge-only");
        assertThrows(SecurityException.class, () -> fixture.demo.binding().submissionGuard().check(fixture.request, authorization, marketing));
        when(fixture.session.getId()).thenReturn(UUID.randomUUID().toString());
        assertThrows(SecurityException.class, () -> fixture.demo.binding().submissionGuard().check(fixture.request, authorization, valid));
        assertThrows(SecurityException.class, () -> fixture.demo.render(fixture.request));
        var roleChanged = new Fixture(); roleChanged.demo.render(roleChanged.request);
        roleChanged.attributes.put("role", "USER");
        assertThrows(SecurityException.class, () -> roleChanged.demo.render(roleChanged.request));
        roleChanged.attributes.put("role", "ADMIN");
        assertThrows(SecurityException.class, () -> roleChanged.demo.render(roleChanged.request));
    }

    @Test void runExpiryClockRollbackAndShutdownFailClosed() throws Exception {
        var rollback = new Fixture();
        rollback.clock.now = rollback.clock.now.minusSeconds(1);
        assertThrows(SecurityException.class, () -> rollback.demo.render(rollback.request));
        var expired = new Fixture(); expired.clock.now = expired.clock.now.plusSeconds(1800);
        assertThrows(SecurityException.class, () -> expired.demo.render(expired.request));
        expired.clock.now = Instant.parse("2026-11-19T18:00:01Z");
        assertThrows(SecurityException.class, () -> expired.demo.render(expired.request));
        var closed = new Fixture(); closed.demo.close();
        assertThrows(SecurityException.class, () -> closed.demo.render(closed.request));
    }

    @Test void pageRouteRejectsDisabledMethodsQueriesAndAnonymousSessions() throws Exception {
        var fixture = new Fixture();
        var servlet = new SyntheticContactDemoServlet();
        var context = mock(jakarta.servlet.ServletContext.class);
        var config = mock(jakarta.servlet.ServletConfig.class);
        when(config.getServletContext()).thenReturn(context); servlet.init(config);
        var response = mock(jakarta.servlet.http.HttpServletResponse.class);
        servlet.service((jakarta.servlet.ServletRequest) fixture.request, (jakarta.servlet.ServletResponse) response);
        verify(response).setStatus(404);
        verify(fixture.request, never()).getSession(anyBoolean());
        when(context.getAttribute(SyntheticContactDemo.ATTRIBUTE)).thenReturn(fixture.demo);
        when(fixture.request.getMethod()).thenReturn("POST");
        servlet.service((jakarta.servlet.ServletRequest) fixture.request, (jakarta.servlet.ServletResponse) response);
        verify(response).setStatus(405);
        when(fixture.request.getMethod()).thenReturn("GET"); when(fixture.request.getQueryString()).thenReturn("owner=other");
        servlet.service((jakarta.servlet.ServletRequest) fixture.request, (jakarta.servlet.ServletResponse) response);
        verify(response).setStatus(400);
        when(fixture.request.getQueryString()).thenReturn(null); when(fixture.request.getSession(false)).thenReturn(null);
        servlet.service((jakarta.servlet.ServletRequest) fixture.request, (jakarta.servlet.ServletResponse) response);
        verify(response).setStatus(401);
        verifyNoInteractions(fixture.store);
    }

    private static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-11-19T18:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }

    private static final class Fixture {
        final MutableClock clock = new MutableClock();
        final ContactProfileJdbcStore store = mock(ContactProfileJdbcStore.class);
        final Map<String, Object> attributes = new HashMap<>(Map.of("role", "ADMIN", "user", "fixture-admin"));
        final HttpSession session = mock(HttpSession.class);
        final HttpServletRequest request = mock(HttpServletRequest.class);
        final SyntheticContactDemo demo = new SyntheticContactDemo(store, new SyntheticContactDemo.Configuration(DATABASE), clock, clock.now);
        Fixture() throws Exception {
            when(session.getId()).thenReturn(UUID.randomUUID().toString());
            when(session.getAttribute(anyString())).thenAnswer(call -> attributes.get(call.getArgument(0)));
            doAnswer(call -> { attributes.put(call.getArgument(0), call.getArgument(1)); return null; }).when(session).setAttribute(anyString(), any());
            doAnswer(call -> { attributes.remove(call.getArgument(0)); return null; }).when(session).removeAttribute(anyString());
            when(request.getSession(false)).thenReturn(session); when(request.getContextPath()).thenReturn("/chat-server");
            when(store.load(any(), any(), any())).thenReturn(Optional.empty());
        }
    }
}
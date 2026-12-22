package com.sim.chatserver.widget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

class WidgetChatMetadataStoreTest {
    @Test
    void upstreamScopeCanonicalizesAliasesWithoutMergingHostsPathsOrSchemes() {
        String scope = WidgetChatMetadataStore.upstreamKey(URI.create("https://LOCAL.TEST:443/api/v1/embed/a/chats"));
        assertEquals(scope, WidgetChatMetadataStore.upstreamKey(URI.create("https://local.test/api/v1/embed/b/chats")));
        assertEquals(scope, WidgetChatMetadataStore.upstreamKey(URI.create("https://local.test/api/")));
        assertNotEquals(scope, WidgetChatMetadataStore.upstreamKey(URI.create("https://other.test/api/")));
        assertNotEquals(scope, WidgetChatMetadataStore.upstreamKey(URI.create("https://local.test/other/api/")));
        assertNotEquals(scope, WidgetChatMetadataStore.upstreamKey(URI.create("http://local.test/api/")));
        assertTrue(scope.matches("[a-f0-9]{64}"));
        for (String value : List.of("https://user:secret@local.test/api", "https://local.test/api?key=secret",
                "file:///tmp/local", "https://local.test/api#fragment", "https://local.test:0/api")) {
            assertThrows(IllegalArgumentException.class, () -> WidgetChatMetadataStore.upstreamKey(URI.create(value)));
        }
    }

    @Test
    void insertUsesScopedPreparedValuesWithoutRawIpOrRawMetadata() throws Exception {
        Connection connection = mock(Connection.class);
        PreparedStatement create = mock(PreparedStatement.class);
        PreparedStatement insert = mock(PreparedStatement.class);
        List<String> sql = new ArrayList<>();
        when(connection.prepareStatement(anyString())).thenAnswer(call -> {
            String statement = call.getArgument(0);
            sql.add(statement);
            return statement.startsWith("CREATE") ? create : insert;
        });
        String scope = "a".repeat(64);
        WidgetChatMetadataStore.insert(connection, scope, "embed-a", List.of(
                new WidgetChatMetadataStore.Row("chat-a", "session-a", "parsed", "string",
                        "https://local.test", "unverified-name", true, true, false)));
        assertEquals(2, sql.size());
        assertTrue(sql.get(0).contains("PRIMARY KEY (upstream_key, embed_id, widget_chat_id)"));
        assertFalse(sql.get(0).contains("ip_address"));
        assertFalse(sql.get(0).contains("connection_information"));
        assertTrue(sql.get(1).contains("ON CONFLICT (upstream_key, embed_id, widget_chat_id) DO NOTHING"));
        verify(insert).setString(1, scope);
        verify(insert).setString(2, "embed-a");
        verify(insert).setString(3, "chat-a");
        verify(insert).setString(4, "session-a");
        verify(insert).setBoolean(9, true);
        verify(insert).setBoolean(10, true);
        verify(insert).setString(11, "upstream_observed_unverified");
        verify(insert).executeBatch();
        verify(connection, never()).commit();
        verify(connection, never()).rollback();
    }

    @Test
    void absentOrInvalidScopeCannotCreateMetadataTables() throws Exception {
        Connection connection = mock(Connection.class);
        WidgetChatMetadataStore.insert(connection, null, null, List.of());
        verifyNoInteractions(connection);
        WidgetChatMetadataStore.Row row = new WidgetChatMetadataStore.Row("chat", "session", "absent", "none", "", "", false, false, false);
        assertThrows(IllegalArgumentException.class, () -> WidgetChatMetadataStore.insert(connection, "invalid", "embed", List.of(row)));
        WidgetChatMetadataStore.Row oversized = new WidgetChatMetadataStore.Row("x".repeat(2049), "session", "parsed", "string", "", "", false, false, false);
        assertThrows(IllegalArgumentException.class, () -> WidgetChatMetadataStore.insert(connection, "a".repeat(64), "embed", List.of(oversized)));
        verifyNoInteractions(connection);
    }
}
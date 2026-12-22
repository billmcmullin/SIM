package com.sim.chatserver.web.profile;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.Map;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import org.junit.jupiter.api.Test;

class SyntheticContactDemoListenerTest {
    @Test void defaultStartupDoesNotReadBindingsOrConnectToTheDatabase() {
        String mode = System.getProperty(SyntheticContactDemoListener.MODE_PROPERTY);
        String database = System.getProperty(SyntheticContactDemoListener.DATABASE_PROPERTY);
        try {
            System.clearProperty(SyntheticContactDemoListener.MODE_PROPERTY); System.clearProperty(SyntheticContactDemoListener.DATABASE_PROPERTY);
            var context = mock(ServletContext.class);
            new SyntheticContactDemoListener().contextInitialized(new ServletContextEvent(context));
            verifyNoInteractions(context);
        } finally {
            if (mode == null) System.clearProperty(SyntheticContactDemoListener.MODE_PROPERTY); else System.setProperty(SyntheticContactDemoListener.MODE_PROPERTY, mode);
            if (database == null) System.clearProperty(SyntheticContactDemoListener.DATABASE_PROPERTY); else System.setProperty(SyntheticContactDemoListener.DATABASE_PROPERTY, database);
        }
    }

    @Test void datasourceUsesOnlyTheExplicitDemoDatabaseAndLocalHost() {
        var configuration = new SyntheticContactDemo.Configuration("sim_contact_demo_" + "b".repeat(32));
        var source = SyntheticContactDemoListener.dataSource(configuration,
                Map.of("DB_HOST", "127.0.0.1", "DB_PORT", "5432", "DB_USER", "fixture", "DB_PASSWORD", "synthetic-only"));
        assertEquals(configuration.database(), source.getDatabaseName());
        assertThrows(IllegalArgumentException.class, () -> SyntheticContactDemoListener.dataSource(configuration,
                Map.of("DB_HOST", "remote.example.test", "DB_USER", "fixture", "DB_PASSWORD", "synthetic-only")));
    }
}
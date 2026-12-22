package com.sim.chatserver.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.api.logging.LogFactory;
import org.junit.jupiter.api.Test;

class WorkflowSchemaTest {
    @Test
    void selectsJulBeforeLoadingFlywayWithoutChangingMigrationSettings() {
        DataSource dataSource = mock(DataSource.class);
        FluentConfiguration configuration = mock(FluentConfiguration.class, RETURNS_SELF);
        Flyway engine = mock(Flyway.class);
        List<String> steps = new ArrayList<>();
        when(configuration.load()).thenAnswer(call -> {
            steps.add("load");
            return engine;
        });
        when(engine.migrate()).thenAnswer(call -> {
            steps.add("migrate");
            return null;
        });
        try (var factory = mockStatic(Flyway.class); var logging = mockStatic(LogFactory.class)) {
            factory.when(Flyway::configure).thenReturn(configuration);
            logging.when(() -> LogFactory.setConfiguration(configuration)).thenAnswer(call -> {
                steps.add("logging");
                return null;
            });

            WorkflowSchema.migrate(dataSource);

            verify(configuration).dataSource(dataSource);
            verify(configuration).loggers("org.flywaydb.core.internal.logging.javautil.JavaUtilLogCreator");
            verify(configuration).table("sim_workflow_schema_history");
            verify(configuration).locations("classpath:db/workflows");
            verify(configuration).baselineOnMigrate(true);
            verify(configuration).baselineVersion("0");
            verify(configuration).cleanDisabled(true);
            assertEquals(List.of("logging", "load", "migrate"), steps);
        }
    }
}
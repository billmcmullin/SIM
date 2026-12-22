package com.sim.chatserver.service;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.logging.LogFactory;

public final class WorkflowSchema {
    private static final String HISTORY_TABLE = "sim_workflow_schema_history";
    private static final String MIGRATION_LOCATION = "classpath:db/workflows";
    private static final String BASELINE_VERSION = "0";
    private static final String LOGGER_CREATOR = "org.flywaydb.core.internal.logging.javautil.JavaUtilLogCreator";
    private WorkflowSchema() { }

    static void migrate(DataSource dataSource) {
        var configuration = Flyway.configure().dataSource(dataSource)
            .loggers(LOGGER_CREATOR)
                .table(HISTORY_TABLE)
                .locations(MIGRATION_LOCATION)
                .baselineOnMigrate(true).baselineVersion(BASELINE_VERSION)
            .cleanDisabled(true);
        LogFactory.setConfiguration(configuration);
        configuration.load().migrate();
    }
}
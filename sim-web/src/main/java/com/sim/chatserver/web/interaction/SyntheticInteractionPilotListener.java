package com.sim.chatserver.web.interaction;

import java.io.IOException;
import java.io.ByteArrayInputStream;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Properties;
import java.util.Set;
import java.util.logging.Logger;
import javax.sql.DataSource;
import com.sim.chatserver.service.identity.PublicInteractionViewService;
import com.sim.chatserver.service.identity.ScopedIdentity;
import com.sim.chatserver.service.identity.SyntheticInteractionPilot;
import com.sim.chatserver.startup.AppDataSourceHolder;
import com.sim.chatserver.util.CommonLiteralConstants;
import jakarta.enterprise.inject.spi.CDI;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.annotation.WebListener;
import jakarta.servlet.http.HttpServletRequest;

@WebListener
public final class SyntheticInteractionPilotListener implements ServletContextListener {
    private static final Logger LOG = Logger.getLogger(SyntheticInteractionPilotListener.class.getCanonicalName());
    private static final String NOT_ACTIVATED = "Synthetic interaction pilot was not activated; no collection or fallback binding was installed";
    private static final String MODE_OFF = CommonLiteralConstants.VALUE_OFF;
    private static final String MODE_KEY = "mode";
    private static final String SCHEMA_KEY = "schema";
    private static final String NAMESPACE_COLUMN = "namespace";
    private static final String EXISTING_BINDING = "An interaction view binding already exists";
    private static final String STARTUP_ACTOR = "synthetic-pilot-startup";
    private static final String MISSING_FIXTURE = "Synthetic fixture is absent or expired";
    private static final String ACTIVATED = "Synthetic-only interaction view activated; real collector remains unchanged";
    static final String MODE_PROPERTY = "sim.synthetic.interaction.mode";
    static final String SCHEMA_PROPERTY = "sim.synthetic.interaction.schema";
    private PublicInteractionViewServlet.Binding installed;

    @Override public void contextInitialized(ServletContextEvent event) {
        ServletContext context = event.getServletContext();
        try {
            String schema = configuredSchema(context);
            if (schema == null) return;
            DataSource source = CDI.current().select(AppDataSourceHolder.class).get().getDataSource();
            install(context, source, schema);
        } catch (IOException | SQLException | RuntimeException failure) {
            LOG.warning(NOT_ACTIVATED);
        }
    }

    static String configuredSchema(ServletContext context) throws IOException {
        String mode = System.getProperty(MODE_PROPERTY);
        String schema = System.getProperty(SCHEMA_PROPERTY);
        if (mode != null || schema != null) {
            if (MODE_OFF.equals(mode)) return null;
            return validatedSchema(mode, schema);
        }
        try (var input = context.getResourceAsStream(SyntheticInteractionPilot.RESOURCE)) {
            if (input == null) return null;
            byte[] bytes = input.readNBytes(4097);
            if (bytes.length > 4096) throw new IllegalArgumentException();
            var properties = new Properties();
            properties.load(new ByteArrayInputStream(bytes));
            if (!properties.stringPropertyNames().equals(Set.of(MODE_KEY, SCHEMA_KEY))) throw new IllegalArgumentException();
            return validatedSchema(properties.getProperty(MODE_KEY), properties.getProperty(SCHEMA_KEY));
        }
    }

    private static String validatedSchema(String mode, String schema) {
        if (!SyntheticInteractionPilot.MODE.equals(mode) || !SyntheticInteractionPilot.validSchema(schema)) {
            throw new IllegalArgumentException();
        }
        return schema;
    }

    void install(ServletContext context, DataSource source, String schema) throws SQLException {
        if (!SyntheticInteractionPilot.validSchema(schema)) throw new IllegalArgumentException();
        if (context.getAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE) != null) {
            throw new IllegalStateException(EXISTING_BINDING);
        }
        try (var connection = source.getConnection();
             var statement = connection.prepareStatement("SELECT mode, namespace FROM " + schema + ".sim_metadata_pilot_marker")) {
            statement.setQueryTimeout(2);
            try (var rows = statement.executeQuery()) {
                if (!rows.next() || !SyntheticInteractionPilot.MODE.equals(rows.getString(MODE_KEY))
                    || !schema.equals(rows.getString(NAMESPACE_COLUMN)) || rows.next()) throw new IllegalStateException();
            }
        }
        var service = PublicInteractionViewService.forSyntheticSchema(source, SyntheticInteractionPilot.policy(), Clock.systemUTC(), schema);
        var site = SyntheticInteractionPilot.site();
        var access = new ScopedIdentity.Access(STARTUP_ACTOR, site.grant().customerId(), ScopedIdentity.Role.ADMIN);
        if (service.observations(access, site.id(), site.grant(), SyntheticInteractionPilot.CHAT_ID, 1).isEmpty()) {
            throw new IllegalStateException(MISSING_FIXTURE);
        }
        installed = new PublicInteractionViewServlet.Binding(service, SyntheticInteractionPilotListener::resolve, true);
        context.setAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE, installed);
        LOG.info(ACTIVATED);
    }

    static PublicInteractionViewServlet.AuthorizedChat resolve(HttpServletRequest request) {
        var session = request.getSession(false);
        if (session == null || !CommonLiteralConstants.ROLE_ADMIN.equals(session.getAttribute(CommonLiteralConstants.ROLE))
                || !request.getParameterMap().isEmpty()) throw new SecurityException();
        Object principal = session.getAttribute(CommonLiteralConstants.VALUE_USER);
        if (!(principal instanceof String actor) || actor.isBlank()) throw new SecurityException();
        var site = SyntheticInteractionPilot.site();
        var access = new ScopedIdentity.Access(actor, site.grant().customerId(), ScopedIdentity.Role.ADMIN);
        return new PublicInteractionViewServlet.AuthorizedChat(access, site.id(), site.grant(), SyntheticInteractionPilot.CHAT_ID);
    }

    @Override public void contextDestroyed(ServletContextEvent event) {
        if (installed != null && event.getServletContext().getAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE) == installed) {
            event.getServletContext().removeAttribute(PublicInteractionViewServlet.BINDING_ATTRIBUTE);
        }
        installed = null;
    }
}
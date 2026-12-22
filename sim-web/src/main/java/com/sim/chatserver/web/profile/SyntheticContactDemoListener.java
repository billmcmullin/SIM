package com.sim.chatserver.web.profile;

import java.sql.SQLException;
import java.time.Clock;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;
import jakarta.servlet.ServletContext;
import jakarta.servlet.ServletContextEvent;
import jakarta.servlet.ServletContextListener;
import jakarta.servlet.annotation.WebListener;
import org.postgresql.ds.PGSimpleDataSource;

@WebListener
public final class SyntheticContactDemoListener implements ServletContextListener {
    private static final String TEXT_EXISTING_CONTACT_BINDING = "Existing contact binding";
    private static final String TEXT_FICTIONAL_ONLY_CONTACT_DEMO_INITIALIZED_REAL_COLLECTION_REMAINS = "Fictional-only contact demo initialized; real collection remains unavailable";
    private static final String TEXT_SYNTHETIC_CONTACT_DEMO_NOT_ACTIVATED_NO_FALLBACK_OR_REAL_COLLECT = "Synthetic contact demo not activated; no fallback or real collection installed";
    private static final String ENV_DB_HOST = "DB_HOST";
    private static final String ENV_DB_PORT = "DB_PORT";
    private static final String DEFAULT_POSTGRES_PORT = "5432";
    private static final String ENV_DB_USER = "DB_USER";
    private static final String ENV_DB_PASSWORD = "DB_PASSWORD";
    private static final String FIELD_POSTGRES = "postgres";
    private static final String FIELD_LOCALHOST = "localhost";
    private static final String TEXT_127_0_0_1 = "127.0.0.1";
    private static final String TEXT_0_9_1_5 = "[0-9]{1,5}";
    private static final String TEXT_INVALID_LOCAL_DEMO_DATASOURCE = "Invalid local demo datasource";

    private static final Logger LOG = Logger.getLogger(SyntheticContactDemoListener.class.getCanonicalName());
    static final String MODE_PROPERTY = "sim.synthetic.contact.mode";
    static final String DATABASE_PROPERTY = "sim.synthetic.contact.database";
    private SyntheticContactDemo installed;

    @Override public void contextInitialized(ServletContextEvent event) {
        try {
            var configuration = SyntheticContactDemo.configuration(System.getProperty(MODE_PROPERTY), System.getProperty(DATABASE_PROPERTY));
            if (configuration == null) return;
            ServletContext context = event.getServletContext();
            if (context.getAttribute(SyntheticContactDemo.ATTRIBUTE) != null || context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE) != null) {
                throw new IllegalStateException(TEXT_EXISTING_CONTACT_BINDING);
            }
            installed = SyntheticContactDemo.start(dataSource(configuration, System.getenv()), configuration, Clock.systemUTC());
            synchronized (context) {
                if (context.getAttribute(SyntheticContactDemo.ATTRIBUTE) != null || context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE) != null) {
                    throw new IllegalStateException(TEXT_EXISTING_CONTACT_BINDING);
                }
                context.setAttribute(SyntheticContactDemo.ATTRIBUTE, installed);
                context.setAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE, installed.binding());
            }
            LOG.info(TEXT_FICTIONAL_ONLY_CONTACT_DEMO_INITIALIZED_REAL_COLLECTION_REMAINS);
        } catch (SQLException | RuntimeException failure) {
            if (installed != null) {
                removeOwned(event.getServletContext());
                installed.close(); installed = null;
            }
            LOG.warning(TEXT_SYNTHETIC_CONTACT_DEMO_NOT_ACTIVATED_NO_FALLBACK_OR_REAL_COLLECT);
        }
    }

    static PGSimpleDataSource dataSource(SyntheticContactDemo.Configuration configuration, Map<String, String> environment) {
        String host = environment.get(ENV_DB_HOST);
        String port = environment.getOrDefault(ENV_DB_PORT, DEFAULT_POSTGRES_PORT);
        String user = environment.get(ENV_DB_USER);
        String password = environment.get(ENV_DB_PASSWORD);
        if (host == null || !Set.of(FIELD_POSTGRES, FIELD_LOCALHOST, TEXT_127_0_0_1).contains(host) || !port.matches(TEXT_0_9_1_5)
                || Integer.parseInt(port) < 1 || Integer.parseInt(port) > 65535 || user == null || user.isBlank()
                || password == null || password.isBlank()) throw new IllegalArgumentException(TEXT_INVALID_LOCAL_DEMO_DATASOURCE);
        var source = new PGSimpleDataSource();
        source.setServerNames(new String[] {host}); source.setPortNumbers(new int[] {Integer.parseInt(port)});
        source.setDatabaseName(configuration.database()); source.setUser(user); source.setPassword(password);
        source.setConnectTimeout(3); source.setSocketTimeout(5);
        return source;
    }

    private void removeOwned(ServletContext context) {
        if (context.getAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE) == installed.binding()) context.removeAttribute(ContactIntakeServlet.BINDING_ATTRIBUTE);
        if (context.getAttribute(SyntheticContactDemo.ATTRIBUTE) == installed) context.removeAttribute(SyntheticContactDemo.ATTRIBUTE);
    }

    @Override public void contextDestroyed(ServletContextEvent event) {
        if (installed != null) { installed.close(); removeOwned(event.getServletContext()); installed = null; }
    }
}
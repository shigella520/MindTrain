package io.github.shigella520.mindtrain.core.testsupport;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * Runs the Spring test contexts against a real PostgreSQL database when
 * {@code MINDTRAIN_TEST_POSTGRES_URL} is set; otherwise the default in-memory H2 configuration is untouched.
 *
 * <p>Every Spring context receives its own random schema (mirroring the random H2 database name), so tests that
 * share fixed IDs or idempotency keys across contexts stay isolated. Schemas are dropped when the JVM exits unless
 * {@code MINDTRAIN_TEST_POSTGRES_KEEP_SCHEMAS=true}.
 */
public class PostgresTestEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {
    public static final String URL = "MINDTRAIN_TEST_POSTGRES_URL";
    public static final String USERNAME = "MINDTRAIN_TEST_POSTGRES_USERNAME";
    public static final String PASSWORD = "MINDTRAIN_TEST_POSTGRES_PASSWORD";
    public static final String KEEP_SCHEMAS = "MINDTRAIN_TEST_POSTGRES_KEEP_SCHEMAS";

    private static final List<String> CREATED_SCHEMAS = new CopyOnWriteArrayList<>();
    private static volatile boolean shutdownHookRegistered;

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String url = setting(environment, URL, null);
        if (url == null) return;
        String username = setting(environment, USERNAME, "postgres");
        String password = setting(environment, PASSWORD, "");
        String schema = "mt_test_" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        Map<String, Object> properties = new HashMap<>();
        properties.put("spring.datasource.url", url + (url.contains("?") ? "&" : "?") + "currentSchema=" + schema);
        properties.put("spring.datasource.username", username);
        properties.put("spring.datasource.password", password);
        properties.put("spring.datasource.driver-class-name", "org.postgresql.Driver");
        properties.put("spring.flyway.schemas", schema);
        properties.put("spring.flyway.default-schema", schema);
        environment.getPropertySources().addFirst(new MapPropertySource("mindtrainPostgresTest", properties));
        CREATED_SCHEMAS.add(schema);
        if (!"true".equalsIgnoreCase(setting(environment, KEEP_SCHEMAS, "false"))) {
            registerCleanup(url, username, password);
        }
    }

    public static boolean enabled() {
        String url = System.getenv(URL);
        if (url == null || url.isBlank()) url = System.getProperty(URL);
        return url != null && !url.isBlank();
    }

    private static String setting(ConfigurableEnvironment environment, String name, String fallback) {
        String value = environment.getProperty(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static synchronized void registerCleanup(String url, String username, String password) {
        if (shutdownHookRegistered) return;
        shutdownHookRegistered = true;
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection connection = DriverManager.getConnection(url, username, password);
                 Statement statement = connection.createStatement()) {
                for (String schema : CREATED_SCHEMAS) statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            } catch (Exception ignored) {
                // Best effort: the test database is disposable.
            }
        }, "mindtrain-postgres-test-schema-cleanup"));
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}

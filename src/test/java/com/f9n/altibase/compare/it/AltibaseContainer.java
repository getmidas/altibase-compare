package com.f9n.altibase.compare.it;

import com.f9n.altibase.compare.ConnectionConfig;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Properties;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * A real Altibase server: Altibase's own {@code altibase/a_plus_edition} image, started with
 * {@code MODE=foreground}, which creates the database {@code mydb} on first start and runs the
 * server in the foreground. The SYS password is the image default, {@code manager}.
 *
 * <p>The image is linux/amd64 only. On an ARM machine Docker runs it emulated, so the first
 * start can take minutes; {@link #awaitReady} waits for a successful login, not just the port.
 */
final class AltibaseContainer extends GenericContainer<AltibaseContainer> {

    /** Pinned; override with ALTIBASE_TEST_IMAGE to try another version. */
    static final String IMAGE = envOrDefault("ALTIBASE_TEST_IMAGE", "altibase/a_plus_edition:7.3");

    static final int PORT = 20300;
    static final String USER = "sys";
    static final String PASSWORD = "manager";
    static final String DATABASE = "mydb";

    AltibaseContainer() {
        super(DockerImageName.parse(IMAGE));
        withEnv("MODE", "foreground");
        withEnv("DB_CHARSET", "UTF8");
        withEnv("NATIONAL_CHARSET", "UTF16");
        withEnv("MEM_MAX_DB_SIZE", "1G");
        // Replication is off by default (port 0); with a port, CREATE REPLICATION works, so the tests can
        // define replications to read back. They are never started: there is no peer.
        withEnv("REPLICATION_PORT_NO", "30000");
        withExposedPorts(PORT);
        withCreateContainerCmdModifier(cmd -> cmd.withPlatform("linux/amd64"));
        waitingFor(Wait.forListeningPort());
        withStartupTimeout(Duration.ofMinutes(8));
    }

    /** "localhost" can resolve to ::1, where Docker's port mapping is not listening. */
    String address() {
        String host = getHost();
        return "localhost".equals(host) ? "127.0.0.1" : host;
    }

    ConnectionConfig config() {
        return new ConnectionConfig(address(), getMappedPort(PORT), USER, PASSWORD, DATABASE, 60);
    }

    /** A plain read-write connection for setting up test data. */
    Connection connect() throws SQLException {
        Properties props = new Properties();
        props.setProperty("user", USER);
        props.setProperty("password", PASSWORD);
        return DriverManager.getConnection(config().jdbcUrl(), props);
    }

    /** Waits until a login works: the port opens before the database accepts sessions. */
    void awaitReady(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        SQLException last = null;
        while (System.nanoTime() < deadline) {
            try (Connection ignored = connect()) {
                return;
            } catch (SQLException e) {
                last = e;
                Thread.sleep(2000);
            }
        }
        throw new IllegalStateException("Altibase did not accept a login within " + timeout + ": "
                + (last == null ? "?" : last.getMessage()));
    }

    private static String envOrDefault(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }
}

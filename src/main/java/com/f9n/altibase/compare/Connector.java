package com.f9n.altibase.compare;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/** Opens read-only Altibase connections with a connect timeout. */
public final class Connector {

    private static final Logger log = LoggerFactory.getLogger(Connector.class);

    private Connector() {}

    /**
     * @param clientInfo shown to DBAs in the server's session list, so the tool's sessions can be told apart
     */
    public static Connection openReadOnly(ConnectionConfig config, String clientInfo) throws SQLException {
        Connection conn = connect(config);
        conn.setReadOnly(true);
        try (var stmt = conn.createStatement()) {
            stmt.execute("exec set_client_info('" + clientInfo + "')");
        } catch (SQLException ignored) {
        }
        return conn;
    }

    static Connection connect(ConnectionConfig config) throws SQLException {
        log.info("Connecting to {}", config.label());

        Properties props = new Properties();
        props.setProperty("user", config.user());
        props.setProperty("password", config.password());

        final SQLException[] holder = new SQLException[1];
        final Connection[] result = new Connection[1];

        Thread connectThread = new Thread(() -> {
            try {
                result[0] = DriverManager.getConnection(config.jdbcUrl(), props);
            } catch (SQLException e) {
                holder[0] = e;
            }
        }, "altibase-connect-" + config.server());
        connectThread.setDaemon(true);
        connectThread.start();

        try {
            connectThread.join(config.connectTimeoutSeconds() * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SQLException("Connection interrupted to " + config.label(), e);
        }

        if (holder[0] != null) throw holder[0];
        if (result[0] != null) {
            log.info("Connected to {} (read-only)", config.label());
            return result[0];
        }
        throw new SQLException("Connection timeout after " + config.connectTimeoutSeconds() + "s to " + config.label());
    }
}

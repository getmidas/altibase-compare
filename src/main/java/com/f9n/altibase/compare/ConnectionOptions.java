package com.f9n.altibase.compare;

import picocli.CommandLine.Option;

/**
 * The options every subcommand takes: which two servers to compare. Each also reads
 * its environment variable, which keeps passwords off the command line.
 */
public class ConnectionOptions {

    @Option(names = {"--source-server"}, description = "Source server hostname/IP", defaultValue = "${ALTIBASE_SOURCE_SERVER:-127.0.0.1}")
    String sourceServer;

    @Option(names = {"--source-port"}, description = "Source server port", defaultValue = "${ALTIBASE_SOURCE_PORT:-20300}")
    int sourcePort;

    @Option(names = {"--source-user"}, description = "Source server username", defaultValue = "${ALTIBASE_SOURCE_USER:-sys}")
    String sourceUser;

    @Option(names = {"--source-password"}, description = "Source server password", defaultValue = "${ALTIBASE_SOURCE_PASSWORD:-manager}")
    String sourcePassword;

    @Option(names = {"--source-database"}, description = "Source database name", defaultValue = "${ALTIBASE_SOURCE_DATABASE:-mydb}")
    String sourceDatabase;

    @Option(names = {"--target-server"}, description = "Target server hostname/IP", defaultValue = "${ALTIBASE_TARGET_SERVER:-127.0.0.1}")
    String targetServer;

    @Option(names = {"--target-port"}, description = "Target server port", defaultValue = "${ALTIBASE_TARGET_PORT:-20300}")
    int targetPort;

    @Option(names = {"--target-user"}, description = "Target server username", defaultValue = "${ALTIBASE_TARGET_USER:-sys}")
    String targetUser;

    @Option(names = {"--target-password"}, description = "Target server password", defaultValue = "${ALTIBASE_TARGET_PASSWORD:-manager}")
    String targetPassword;

    @Option(names = {"--target-database"}, description = "Target database name", defaultValue = "${ALTIBASE_TARGET_DATABASE:-mydb}")
    String targetDatabase;

    @Option(names = {"--connect-timeout"}, description = "Connection timeout in seconds", defaultValue = "${ALTIBASE_CONNECT_TIMEOUT:-10}")
    int connectTimeout;

    @Option(names = {"--source-label"}, description = "Name shown for the source in a markdown or json report, e.g. its host name", defaultValue = "${ALTIBASE_SOURCE_LABEL:-}")
    String sourceLabel;

    @Option(names = {"--target-label"}, description = "Name shown for the destination in a markdown or json report", defaultValue = "${ALTIBASE_TARGET_LABEL:-}")
    String targetLabel;

    public ConnectionConfig source() {
        return new ConnectionConfig(sourceServer, sourcePort, sourceUser, sourcePassword, sourceDatabase, connectTimeout);
    }

    public ConnectionConfig target() {
        return new ConnectionConfig(targetServer, targetPort, targetUser, targetPassword, targetDatabase, connectTimeout);
    }

    /** The name a report shows for the source: the label when given, else the address. */
    public String sourceName() {
        return sourceLabel == null || sourceLabel.isBlank() ? source().label() : sourceLabel;
    }

    public String targetName() {
        return targetLabel == null || targetLabel.isBlank() ? target().label() : targetLabel;
    }

    public String sourceLabelOrNull() {
        return sourceLabel;
    }

    public String targetLabelOrNull() {
        return targetLabel;
    }
}

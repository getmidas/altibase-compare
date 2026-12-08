package com.f9n.altibase.compare.data;

import com.f9n.altibase.compare.ConnectionConfig;
import com.f9n.altibase.compare.ConnectionOptions;
import com.f9n.altibase.compare.Connector;
import com.f9n.altibase.compare.LoggingOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.concurrent.Callable;

@Command(
        name = "data",
        mixinStandardHelpOptions = true,
        description = {
            "Compare the data of two Altibase servers (read-only).",
            "1. count(1) of every table on both sides; tables that differ, or exist on one side only, are reported.",
            "2. Row based compare of every table with count(1) > 1: both sides are read sorted by primary key and "
                    + "merged in one pass (tables without a primary key are matched on the whole row).",
            ""
        },
        footer = {
            "",
            "Exit status: 0 no differences, 2 differences found, 1 error (also when a table could not be compared; the report is still printed).",
            "Rows may hold customer data: the report shows keys and column names only, unless --show-values is given."
        }
)
public class DataCommand implements Callable<Integer> {

    private static final Logger log = LoggerFactory.getLogger(DataCommand.class);

    @Mixin
    private ConnectionOptions connection;

    @Mixin
    private LoggingOptions logging;

    @Option(names = {"--schemas"}, description = "Comma-separated list of schemas to compare (default: all non-system)", split = ",")
    private List<String> schemas = List.of();

    @Option(names = {"--tables"}, description = "Only these tables: TABLE or SCHEMA.TABLE, comma-separated; * and ? are wildcards (quote them in the shell)", split = ",")
    private List<String> tables = List.of();

    @Option(names = {"--exclude-tables"}, description = "Leave these tables out: TABLE or SCHEMA.TABLE, comma-separated; * and ? are wildcards, e.g. 'POSITION_*_MONDAY' (quote them in the shell)", split = ",")
    private List<String> excludeTables = List.of();

    @Option(names = {"--format"}, description = "Report format: text (default), markdown or json", defaultValue = "${ALTIBASE_FORMAT:-text}")
    private String format;

    @Option(names = {"--no-row-compare"}, description = "Only compare count(1); skip the row based compare", defaultValue = "false")
    private boolean noRowCompare;

    @Option(names = {"--row-compare-min-count"}, description = "Row compare tables that have more than this many rows on either side (default: ${DEFAULT-VALUE})", defaultValue = "1")
    private long rowCompareMinCount;

    @Option(names = {"--only-differing"}, description = "Row compare only the tables whose counts differ", defaultValue = "false")
    private boolean onlyDiffering;

    @Option(names = {"--max-diffs-per-table"}, description = "Stop a table's row compare after this many differences, 0 = no limit (default: ${DEFAULT-VALUE}). With --fix-sql the compare is never cut short; the limit only caps how many differences the report lists", defaultValue = "100")
    private int maxDiffsPerTable;

    @Option(names = {"--fetch-size"}, description = "JDBC fetch size for the row compare (default: ${DEFAULT-VALUE})", defaultValue = "5000")
    private int fetchSize;

    @Option(names = {"--replicated-only"}, description = "Compare only the tables that are in an Altibase replication (on either server)", defaultValue = "false")
    private boolean replicatedOnly;

    @Option(names = {"--fix-sql"}, paramLabel = "FILE", description = {
            "Also write the SQL that makes the TARGET equal the SOURCE: DELETE for rows only in the target, UPDATE for changed rows,",
            "INSERT for rows only in the source. It is only written, never run, and it holds row values (customer data), so the file is readable by its owner only."})
    private Path fixSql;

    @Option(names = {"--show-values"}, description = "Print column values in the report; by default only keys and column names", defaultValue = "false")
    private boolean showValues;

    @Override
    public Integer call() {
        logging.apply();

        DataOptions options = new DataOptions();
        try {
            options.format = DataOptions.Format.parse(format);
        } catch (IllegalArgumentException e) {
            System.err.println("ERROR: " + e.getMessage());
            return 1;
        }
        if (rowCompareMinCount < 0 || maxDiffsPerTable < 0 || fetchSize < 1) {
            System.err.println("ERROR: --row-compare-min-count and --max-diffs-per-table must not be negative, --fetch-size must be at least 1");
            return 1;
        }
        options.schemas = schemas.stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
        options.includeTables = tables;
        options.excludeTables = excludeTables;
        options.rowCompare = !noRowCompare;
        options.rowCompareMinCount = rowCompareMinCount;
        options.onlyDiffering = onlyDiffering;
        options.maxDiffsPerTable = maxDiffsPerTable;
        options.fetchSize = fetchSize;
        options.showValues = showValues;
        options.replicatedOnly = replicatedOnly;
        if (fixSql != null) {
            if (noRowCompare) {
                System.err.println("ERROR: --fix-sql needs the row based compare; do not combine it with --no-row-compare");
                return 1;
            }
            options.fixSql = fixSql;
        }

        ConnectionConfig sourceConfig = connection.source();
        ConnectionConfig targetConfig = connection.target();
        try (Connection source = open(sourceConfig);
                Connection target = open(targetConfig)) {
            Report report = new DataCompare(Catalog.altibase(), options)
                    .run(source, target, connection.sourceName(), connection.targetName());
            System.out.print(ReportWriter.render(report));
            System.out.flush();
            if (report.fix != null) {
                System.err.println("Fix script written to " + report.fix.path() + ": " + report.fix.statements()
                        + " statement(s). It holds row values; review it before running it on the target ("
                        + connection.targetName() + ").");
            }
            if (report.failedTables() > 0) {
                System.err.println(report.failedTables()
                        + " table(s) could not be compared; see the Errors section of the report.");
                return 1;
            }
            return report.totalDifferences() > 0 ? 2 : 0;
        } catch (SQLException e) {
            log.error("Data compare failed: {}", e.getMessage());
            System.err.println("ERROR: " + e.getMessage());
            return 1;
        } catch (CompareException e) {
            log.error("Data compare failed: {}", e.getMessage());
            System.err.println("ERROR: " + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("ERROR: interrupted");
            return 1;
        }
    }

    private static Connection open(ConnectionConfig config) throws SQLException {
        try {
            return Connector.openReadOnly(config, "altibase-compare-data");
        } catch (SQLException e) {
            throw new SQLException("Cannot connect to " + config.label() + ": " + e.getMessage(), e);
        }
    }
}

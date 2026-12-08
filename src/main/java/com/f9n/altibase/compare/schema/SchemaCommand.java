package com.f9n.altibase.compare.schema;

import com.f9n.altibase.compare.ConnectionConfig;
import com.f9n.altibase.compare.ConnectionOptions;
import com.f9n.altibase.compare.Connector;
import com.f9n.altibase.compare.LoggingOptions;
import com.f9n.altibase.compare.schema.model.DiffResult;
import com.f9n.altibase.compare.schema.model.SchemaSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.Callable;

@Command(
        name = "schema",
        mixinStandardHelpOptions = true,
        description = "Compare the schemas (tables, indexes, constraints, triggers, procedures, sequences, views) of two Altibase servers and detect drift.",
        footer = "Exit status: 0 no differences, 2 differences found, 1 error."
)
public class SchemaCommand implements Callable<Integer> {

    private static final Logger log = LoggerFactory.getLogger(SchemaCommand.class);

    @Mixin
    private ConnectionOptions connection;

    @Mixin
    private LoggingOptions logging;

    @Option(names = {"--schemas"}, description = "Comma-separated list of schemas to compare (default: all non-system)", split = ",")
    private Set<String> schemas = Set.of();

    @Option(names = {"--cache-dir"}, description = "Directory for caching schema snapshots")
    private Path cacheDir;

    @Option(names = {"--cache-ttl"}, description = "Cache TTL in seconds (default: 3600)", defaultValue = "3600")
    private long cacheTtlSeconds;

    @Option(names = {"--no-cache"}, description = "Disable caching completely (no read, no write)", defaultValue = "false")
    private boolean noCache;

    @Option(names = {"--refresh-cache"}, description = "Ignore existing cache but write new results", defaultValue = "false")
    private boolean refreshCache;

    @Option(names = {"--format"}, description = "Report format: text (default), markdown (source/destination tables and diff blocks) or json (for tools and scripts)", defaultValue = "${ALTIBASE_FORMAT:-text}")
    private String format;

    @Option(names = {"--no-color"}, description = "Disable colored output", defaultValue = "false")
    private boolean noColor;

    @Override
    public Integer call() {
        logging.apply();

        ConnectionConfig sourceConfig = connection.source();
        ConnectionConfig targetConfig = connection.target();

        Set<String> schemaFilter = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        schemaFilter.addAll(schemas);

        SchemaCache cache = resolveCache();

        SchemaSnapshot sourceSnapshot = loadOrExtract(sourceConfig, schemaFilter, cache);
        if (sourceSnapshot == null) return 1;

        SchemaSnapshot targetSnapshot = loadOrExtract(targetConfig, schemaFilter, cache);
        if (targetSnapshot == null) return 1;

        DiffResult result = new SchemaDiffer().diff(sourceSnapshot, targetSnapshot);

        String sourceLabel = connection.sourceLabelOrNull();
        String targetLabel = connection.targetLabelOrNull();
        if ("markdown".equalsIgnoreCase(format) || "md".equalsIgnoreCase(format)) {
            new MarkdownPrinter(System.out, sourceLabel, targetLabel).print(result);
        } else if ("json".equalsIgnoreCase(format)) {
            new JsonPrinter(System.out, sourceLabel, targetLabel).print(result);
        } else if ("text".equalsIgnoreCase(format)) {
            boolean useColor = !noColor && System.console() != null;
            new DiffPrinter(System.out, useColor).print(result);
        } else {
            System.err.println("ERROR: unknown --format '" + format + "' (use text, markdown or json)");
            return 1;
        }

        return result.hasDifferences() ? 2 : 0;
    }

    private SchemaSnapshot loadOrExtract(ConnectionConfig config, Set<String> schemaFilter, SchemaCache cache) {
        // The connection is opened only when a part is not in the cache, and every
        // finished part is cached at once, so a failed run resumes where it stopped.
        try (SchemaExtractor extractor = new SchemaExtractor(
                () -> Connector.openReadOnly(config, "altibase-compare-schema"), config, schemaFilter)) {
            return extractor.extract(cache);
        } catch (SQLException e) {
            log.error("Failed to extract schema from {}: {}", config.label(), e.getMessage());
            System.err.println("ERROR: Cannot connect to " + config.label() + ": " + e.getMessage());
            return null;
        }
    }

    private SchemaCache resolveCache() {
        if (noCache) return null;
        Path dir = cacheDir;
        if (dir == null) {
            dir = Path.of(System.getProperty("user.home"), ".altibase-compare", "schema-cache");
        }
        return new SchemaCache(dir, Duration.ofSeconds(cacheTtlSeconds), !refreshCache);
    }
}

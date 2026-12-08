package com.f9n.altibase.compare.schema;

import com.f9n.altibase.compare.ConnectionConfig;
import com.f9n.altibase.compare.schema.model.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

public class SchemaExtractor implements AutoCloseable {

    /** Opens the connection the first time it is needed, so a fully cached run never connects. */
    @FunctionalInterface
    public interface ConnectionSource {
        Connection open() throws SQLException;
    }

    @FunctionalInterface
    interface SqlSupplier<T> {
        T get() throws SQLException;
    }

    private static final Logger log = LoggerFactory.getLogger(SchemaExtractor.class);

    private final ConnectionSource source;
    private Connection connection;
    private final boolean ownsConnection;
    private final ConnectionConfig config;
    private final Set<String> schemaFilter;

    /** Failures that were logged and skipped; a part extracted while this grew is incomplete. */
    private int softFailures;
    private int partsReused;
    private int partsExtracted;

    public SchemaExtractor(Connection connection, ConnectionConfig config, Set<String> schemaFilter) {
        this.source = null;
        this.connection = connection;
        this.ownsConnection = false;
        this.config = config;
        this.schemaFilter = schemaFilter;
    }

    public SchemaExtractor(ConnectionSource source, ConnectionConfig config, Set<String> schemaFilter) {
        this.source = source;
        this.ownsConnection = true;
        this.config = config;
        this.schemaFilter = schemaFilter;
    }

    private Connection conn() throws SQLException {
        if (connection == null) {
            connection = source.open();
        }
        return connection;
    }

    /** Closes the connection if this extractor opened it. */
    @Override
    public void close() {
        if (ownsConnection && connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
            }
            connection = null;
        }
    }

    public SchemaSnapshot extract() throws SQLException {
        return extract(null);
    }

    /**
     * Extracts the schema, schema by schema and object type by object type. With a
     * cache every finished part is stored at once and parts already cached are
     * reused, so a failed run is resumed rather than repeated.
     */
    public SchemaSnapshot extract(SchemaCache cache) throws SQLException {
        Instant start = Instant.now();
        log.info("Extracting schema from {}", config.label());

        List<String> schemas = schemaNames(cache);
        log.info("Found {} schema(s): {}", schemas.size(), schemas);

        List<TableInfo> tables = new ArrayList<>();
        List<IndexInfo> indexes = new ArrayList<>();
        List<ConstraintInfo> constraints = new ArrayList<>();
        List<TriggerInfo> triggers = new ArrayList<>();
        List<ProcedureInfo> procedures = new ArrayList<>();
        List<SequenceInfo> sequences = new ArrayList<>();
        List<ViewInfo> views = new ArrayList<>();

        for (String schema : schemas) {
            Instant schemaStart = Instant.now();
            List<String> one = List.of(schema);

            List<TableInfo> schemaTables = part(cache, schema, SchemaCache.Part.TABLES, TableInfo.class, () -> extractTables(one), true);
            tables.addAll(schemaTables);
            indexes.addAll(part(cache, schema, SchemaCache.Part.INDEXES, IndexInfo.class, () -> extractIndexes(schemaTables), false));
            constraints.addAll(part(cache, schema, SchemaCache.Part.CONSTRAINTS, ConstraintInfo.class, () -> extractConstraints(one), false));
            triggers.addAll(part(cache, schema, SchemaCache.Part.TRIGGERS, TriggerInfo.class, () -> extractTriggers(one), false));
            procedures.addAll(part(cache, schema, SchemaCache.Part.PROCEDURES, ProcedureInfo.class, () -> extractProcedures(one), false));

            sequences.addAll(part(cache, schema, SchemaCache.Part.SEQUENCES, SequenceInfo.class, () -> sequencesOf(schema), false));

            views.addAll(part(cache, schema, SchemaCache.Part.VIEWS, ViewInfo.class, () -> extractViews(one), false));
            log.debug("Schema {} done in {}ms", schema, Duration.between(schemaStart, Instant.now()).toMillis());
        }

        log.info("Found {} table(s), {} index(es), {} constraint(s), {} trigger(s), {} procedure/function(s), {} sequence(s), {} view(s)",
                tables.size(), indexes.size(), constraints.size(), triggers.size(), procedures.size(), sequences.size(), views.size());
        long elapsed = Duration.between(start, Instant.now()).toMillis();
        if (cache != null) {
            log.info("Cache: {} part(s) reused, {} extracted", partsReused, partsExtracted);
        }
        log.info("Schema extraction completed in {}ms from {}", elapsed, config.label());

        // Parts served from the cache are older than this run: the snapshot is as old as its oldest part.
        Instant extractedAt = Instant.now();
        if (cache != null) {
            Instant oldest = cache.oldestRead(config).orElse(extractedAt);
            if (oldest.isBefore(extractedAt)) extractedAt = oldest;
        }

        return new SchemaSnapshot(
                config.server(), config.port(), config.database(),
                extractedAt, schemas, tables, indexes, constraints, triggers, procedures, sequences, views
        );
    }

    /** One query lists the sequences of every schema; it runs the first time a schema's sequences are not cached. */
    private List<SequenceInfo> allSequences;

    private List<SequenceInfo> sequencesOf(String schema) {
        if (allSequences == null) {
            allSequences = extractSequences();
        }
        return allSequences.stream().filter(sq -> sq.schema().equalsIgnoreCase(schema)).toList();
    }

    /** The schemas to compare: all non-system schemas (cached), narrowed by the filter. */
    private List<String> schemaNames(SchemaCache cache) throws SQLException {
        List<String> all = cache == null ? null : cache.loadSchemas(config).orElse(null);
        if (all == null) {
            all = extractAllSchemas();
            if (cache != null) cache.saveSchemas(config, all);
        }
        List<String> result = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        for (String name : all) {
            if (schemaFilter.isEmpty() || schemaFilter.contains(name.toUpperCase())) {
                result.add(name);
                log.debug("  schema: {}", name);
            } else {
                skipped.add(name);
            }
        }
        if (!skipped.isEmpty()) {
            log.debug("Skipped schemas (not in filter): {}", skipped);
        }
        return result;
    }

    /**
     * One part of one schema: from the cache when fresh, otherwise extracted and
     * stored at once. A part that was only partly extracted (a failure was logged
     * and skipped) is returned but not cached, so it is retried next time.
     *
     * @param required whether a SQL failure aborts the run (tables) or only skips the part
     */
    <T> List<T> part(SchemaCache cache, String schema, SchemaCache.Part part, Class<T> type,
                     SqlSupplier<List<T>> extract, boolean required) throws SQLException {
        if (cache != null) {
            Optional<List<T>> hit = cache.load(config, schema, part, type);
            if (hit.isPresent()) {
                partsReused++;
                log.debug("  {} {}: cached ({} item(s))", schema, part.name().toLowerCase(), hit.get().size());
                return hit.get();
            }
        }

        int failuresBefore = softFailures;
        List<T> items;
        try {
            items = extract.get();
        } catch (SQLException e) {
            if (required) throw e;
            log.warn("Failed to extract {} of schema {} (not available?), skipping: {}", part.name().toLowerCase(), schema, e.getMessage());
            return List.of();
        }
        partsExtracted++;
        if (softFailures != failuresBefore) {
            log.warn("{} of schema {} is incomplete and will not be cached", part.name().toLowerCase(), schema);
        } else if (cache != null) {
            cache.save(config, schema, part, items);
        }
        return items;
    }

    private List<String> extractAllSchemas() throws SQLException {
        List<String> result = new ArrayList<>();
        String sql = "SELECT USER_ID, USER_NAME FROM SYSTEM_.SYS_USERS_ WHERE USER_ID > 1 ORDER BY USER_NAME";
        try (Statement stmt = conn().createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                result.add(rs.getString(2).trim());
            }
        }
        return result;
    }

    private List<TableInfo> extractTables(List<String> schemas) throws SQLException {
        List<TableInfo> tables = new ArrayList<>();
        DatabaseMetaData meta = conn().getMetaData();

        for (String schema : schemas) {
            Instant schemaStart = Instant.now();
            List<String> tableNames = new ArrayList<>();
            try (ResultSet rs = meta.getTables(null, schema, "%", new String[]{"TABLE"})) {
                while (rs.next()) {
                    tableNames.add(rs.getString("TABLE_NAME"));
                }
            }

            log.debug("Schema {}: found {} table(s)", schema, tableNames.size());
            for (String tableName : tableNames) {
                List<ColumnInfo> columns = extractColumns(meta, schema, tableName);
                tables.add(new TableInfo(schema, tableName, columns));
                log.debug("  table: {}.{} ({} columns)", schema, tableName, columns.size());
            }
            long elapsed = Duration.between(schemaStart, Instant.now()).toMillis();
            log.debug("Schema {} tables extracted in {}ms", schema, elapsed);
        }
        return tables;
    }

    private List<ColumnInfo> extractColumns(DatabaseMetaData meta, String schema, String tableName) throws SQLException {
        List<ColumnInfo> columns = new ArrayList<>();
        try (ResultSet rs = meta.getColumns(null, schema, tableName, "%")) {
            while (rs.next()) {
                ColumnInfo col = new ColumnInfo(
                        rs.getString("COLUMN_NAME"),
                        rs.getString("TYPE_NAME"),
                        rs.getInt("COLUMN_SIZE"),
                        rs.getInt("DECIMAL_DIGITS"),
                        rs.getInt("NULLABLE") == DatabaseMetaData.columnNullable,
                        rs.getString("COLUMN_DEF"),
                        rs.getInt("ORDINAL_POSITION")
                );
                columns.add(col);
                log.trace("    column: {} {} nullable={} default={}", col.name(), col.fullType(), col.nullable(), col.defaultValue());
            }
        }
        columns.sort(Comparator.comparingInt(ColumnInfo::ordinalPosition));
        return columns;
    }

    List<IndexInfo> extractIndexes(List<TableInfo> tables) {
        List<IndexInfo> result = new ArrayList<>();
        DatabaseMetaData meta;
        try {
            meta = conn().getMetaData();
        } catch (SQLException e) {
            log.warn("Failed to extract indexes, skipping: {}", e.getMessage());
            softFailures++;
            return List.of();
        }

        for (TableInfo table : tables) {
            result.addAll(extractTableIndexes(meta, table.schema(), table.name()));
        }
        return result;
    }

    private List<IndexInfo> extractTableIndexes(DatabaseMetaData meta, String schema, String tableName) {
        Map<String, Boolean> uniqueByName = new LinkedHashMap<>();
        Map<String, String> typeByName = new LinkedHashMap<>();
        Map<String, SortedMap<Integer, String>> columnsByName = new LinkedHashMap<>();

        try (ResultSet rs = meta.getIndexInfo(null, schema, tableName, false, true)) {
            while (rs.next()) {
                if (rs.getShort("TYPE") == DatabaseMetaData.tableIndexStatistic) continue;
                String indexName = rs.getString("INDEX_NAME");
                String columnName = rs.getString("COLUMN_NAME");
                if (indexName == null || columnName == null) continue;
                indexName = indexName.trim();

                uniqueByName.put(indexName, !rs.getBoolean("NON_UNIQUE"));
                typeByName.put(indexName, indexTypeName(rs.getShort("TYPE")));

                String direction = "D".equalsIgnoreCase(rs.getString("ASC_OR_DESC")) ? "DESC" : "ASC";
                columnsByName
                        .computeIfAbsent(indexName, k -> new TreeMap<>())
                        .put((int) rs.getShort("ORDINAL_POSITION"), columnName.trim() + " " + direction);
            }
        } catch (SQLException e) {
            log.warn("Failed to extract indexes for {}.{}, skipping table: {}", schema, tableName, e.getMessage());
            softFailures++;
            return List.of();
        }

        List<IndexInfo> result = new ArrayList<>();
        for (String indexName : columnsByName.keySet()) {
            IndexInfo idx = new IndexInfo(
                    schema, tableName, indexName,
                    uniqueByName.get(indexName),
                    typeByName.get(indexName),
                    List.copyOf(columnsByName.get(indexName).values())
            );
            result.add(idx);
            log.debug("  index: {} unique={} type={} columns={}", idx.qualifiedName(), idx.unique(), idx.indexType(), idx.columns());
        }
        return result;
    }

    private static String indexTypeName(short type) {
        return switch (type) {
            case DatabaseMetaData.tableIndexClustered -> "CLUSTERED";
            case DatabaseMetaData.tableIndexHashed -> "HASH";
            default -> "OTHER";
        };
    }

    List<ConstraintInfo> extractConstraints(List<String> schemas) throws SQLException {
        List<ConstraintInfo> result = new ArrayList<>();
        // NOT NULL constraints (type 1) are skipped: column nullability is already
        // compared per table, and each one carries an auto-generated name.
        // TABLE_TYPE = 'T' skips sequence backing objects (SEQ_X$SEQ), which carry
        // auto-created PRIMARY/TIMESTAMP constraints on every server.
        String sql = """
                SELECT C.CONSTRAINT_ID, C.CONSTRAINT_NAME, C.CONSTRAINT_TYPE,
                       T.TABLE_NAME, RT.TABLE_NAME, C.CHECK_CONDITION
                FROM SYSTEM_.SYS_CONSTRAINTS_ C
                JOIN SYSTEM_.SYS_TABLES_ T ON C.TABLE_ID = T.TABLE_ID
                JOIN SYSTEM_.SYS_USERS_ U ON T.USER_ID = U.USER_ID
                LEFT OUTER JOIN SYSTEM_.SYS_TABLES_ RT ON C.REFERENCED_TABLE_ID = RT.TABLE_ID
                WHERE U.USER_NAME = ? AND C.CONSTRAINT_TYPE <> 1 AND T.TABLE_TYPE = 'T'
                ORDER BY T.TABLE_NAME, C.CONSTRAINT_NAME
                """;

        for (String schema : schemas) {
            int count = 0;
            try (PreparedStatement ps = conn().prepareStatement(sql)) {
                ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long constraintId = rs.getLong(1);
                        String name = rs.getString(2).trim();
                        String type = constraintTypeName(rs.getInt(3));
                        String tableName = rs.getString(4).trim();
                        String refTable = rs.getString(5);
                        String checkCondition = rs.getString(6);

                        List<String> columns = extractConstraintColumns(constraintId);
                        ConstraintInfo con = new ConstraintInfo(
                                schema, tableName, name, type, columns,
                                refTable != null ? refTable.trim() : null,
                                checkCondition
                        );
                        result.add(con);
                        log.debug("  constraint: {} type={} columns={}", con.qualifiedName(), type, columns);
                        count++;
                    }
                }
            }
            log.debug("Schema {}: {} constraint(s)", schema, count);
        }
        return result;
    }

    private List<String> extractConstraintColumns(long constraintId) throws SQLException {
        List<String> columns = new ArrayList<>();
        String sql = """
                SELECT COL.COLUMN_NAME
                FROM SYSTEM_.SYS_CONSTRAINT_COLUMNS_ CC
                JOIN SYSTEM_.SYS_COLUMNS_ COL ON CC.COLUMN_ID = COL.COLUMN_ID
                WHERE CC.CONSTRAINT_ID = ?
                ORDER BY CC.CONSTRAINT_COL_ORDER
                """;
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            ps.setLong(1, constraintId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    columns.add(rs.getString(1).trim());
                }
            }
        }
        return columns;
    }

    private static String constraintTypeName(int type) {
        return switch (type) {
            case 0 -> "FOREIGN KEY";
            case 1 -> "NOT NULL";
            case 2 -> "UNIQUE";
            case 3 -> "PRIMARY KEY";
            case 5 -> "TIMESTAMP";
            case 6 -> "LOCAL UNIQUE";
            case 7 -> "CHECK";
            default -> "TYPE_" + type;
        };
    }

    List<TriggerInfo> extractTriggers(List<String> schemas) throws SQLException {
        List<TriggerInfo> result = new ArrayList<>();
        String sql = """
                SELECT TR.TRIGGER_OID, TR.TRIGGER_NAME, T.TABLE_NAME, TR.IS_ENABLE
                FROM SYSTEM_.SYS_TRIGGERS_ TR
                JOIN SYSTEM_.SYS_USERS_ U ON TR.USER_ID = U.USER_ID
                JOIN SYSTEM_.SYS_TABLES_ T ON TR.TABLE_ID = T.TABLE_ID
                WHERE U.USER_NAME = ?
                ORDER BY TR.TRIGGER_NAME
                """;

        for (String schema : schemas) {
            int count = 0;
            try (PreparedStatement ps = conn().prepareStatement(sql)) {
                ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long triggerOid = rs.getLong(1);
                        String name = rs.getString(2).trim();
                        String tableName = rs.getString(3).trim();
                        boolean enabled = isEnabled(rs.getString(4));
                        String source = extractTriggerSource(triggerOid);
                        result.add(new TriggerInfo(schema, tableName, name, enabled, source));
                        log.debug("  trigger: {}.{} on {} enabled={} (source={}chars)", schema, name, tableName, enabled, source.length());
                        count++;
                    }
                }
            }
            log.debug("Schema {}: {} trigger(s)", schema, count);
        }
        return result;
    }

    // IS_ENABLE is 'T'/'F' on some Altibase versions and 1/0 on others
    private static boolean isEnabled(String value) {
        if (value == null) return true;
        String v = value.trim();
        return v.equalsIgnoreCase("T") || v.equals("1") || v.equalsIgnoreCase("Y");
    }

    private String extractTriggerSource(long triggerOid) throws SQLException {
        StringBuilder sb = new StringBuilder();
        String sql = "SELECT SUBSTRING FROM SYSTEM_.SYS_TRIGGER_STRINGS_ WHERE TRIGGER_OID = ? ORDER BY SEQNO";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            ps.setLong(1, triggerOid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String chunk = rs.getString(1);
                    if (chunk != null) sb.append(chunk);
                }
            }
        }
        return sb.toString();
    }

    private List<ProcedureInfo> extractProcedures(List<String> schemas) throws SQLException {
        List<ProcedureInfo> result = new ArrayList<>();
        String sql = """
                SELECT P.PROC_OID, P.PROC_NAME, U.USER_NAME,
                       CASE P.OBJECT_TYPE WHEN 0 THEN 'PROCEDURE' WHEN 1 THEN 'FUNCTION' ELSE 'OTHER' END
                FROM SYSTEM_.SYS_PROCEDURES_ P
                JOIN SYSTEM_.SYS_USERS_ U ON P.USER_ID = U.USER_ID
                WHERE U.USER_NAME = ?
                ORDER BY P.PROC_NAME
                """;

        for (String schema : schemas) {
            int count = 0;
            try (PreparedStatement ps = conn().prepareStatement(sql)) {
                ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long procOid = rs.getLong(1);
                        String name = rs.getString(2).trim();
                        String type = rs.getString(4).trim();
                        String source = extractProcedureSource(procOid);
                        result.add(new ProcedureInfo(schema, name, type, source));
                        log.debug("  {}: {}.{} (source={}chars)", type.toLowerCase(), schema, name, source.length());
                        count++;
                    }
                }
            }
            log.debug("Schema {}: {} procedure/function(s)", schema, count);
        }
        return result;
    }

    private String extractProcedureSource(long procOid) throws SQLException {
        StringBuilder sb = new StringBuilder();
        String sql = "SELECT PARSE FROM SYSTEM_.SYS_PROC_PARSE_ WHERE PROC_OID = ? ORDER BY SEQ_NO";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            ps.setLong(1, procOid);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String chunk = rs.getString(1);
                    if (chunk != null) sb.append(chunk);
                }
            }
        }
        return sb.toString();
    }

    List<SequenceInfo> extractSequences() {
        try {
            List<SequenceInfo> result = tryExtractFromSysTables();
            return applySchemaFilter(result);
        } catch (SQLException e) {
            log.warn("Failed to extract sequences: {}", e.getMessage());
            softFailures++;
            return List.of();
        }
    }

    private List<SequenceInfo> tryExtractFromSysTables() throws SQLException {
        List<SequenceInfo> result = new ArrayList<>();
        String sql = """
                SELECT U.USER_NAME, T.TABLE_NAME
                FROM SYSTEM_.SYS_TABLES_ T
                JOIN SYSTEM_.SYS_USERS_ U ON T.USER_ID = U.USER_ID
                WHERE T.TABLE_TYPE = 'S' AND U.USER_ID > 1
                ORDER BY U.USER_NAME, T.TABLE_NAME
                """;
        try (Statement stmt = conn().createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                String user = rs.getString(1).trim();
                String seqName = rs.getString(2).trim();
                // min/max/cycle/cache are not exposed in a central system table on this version
                result.add(new SequenceInfo(user, seqName, 0, 0, "N/A", 0));
                log.debug("  sequence: {}.{}", user, seqName);
            }
        }
        return result;
    }

    private List<SequenceInfo> applySchemaFilter(List<SequenceInfo> result) {
        if (!schemaFilter.isEmpty()) {
            result = result.stream()
                    .filter(s -> schemaFilter.contains(s.schema().toUpperCase()))
                    .toList();
        }
        return result;
    }

    private List<ViewInfo> extractViews(List<String> schemas) throws SQLException {
        List<ViewInfo> result = new ArrayList<>();
        String sql = """
                SELECT T.TABLE_ID, T.TABLE_NAME, U.USER_NAME
                FROM SYSTEM_.SYS_TABLES_ T
                JOIN SYSTEM_.SYS_USERS_ U ON T.USER_ID = U.USER_ID
                WHERE T.TABLE_TYPE = 'V' AND U.USER_NAME = ?
                ORDER BY T.TABLE_NAME
                """;

        for (String schema : schemas) {
            int count = 0;
            try (PreparedStatement ps = conn().prepareStatement(sql)) {
                ps.setString(1, schema);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long tableId = rs.getLong(1);
                        String viewName = rs.getString(2).trim();
                        String source = extractViewSource(tableId);
                        result.add(new ViewInfo(schema, viewName, source));
                        log.debug("  view: {}.{} (source={}chars)", schema, viewName, source.length());
                        count++;
                    }
                }
            }
            log.debug("Schema {}: {} view(s)", schema, count);
        }
        return result;
    }

    private String extractViewSource(long viewId) {
        StringBuilder sb = new StringBuilder();
        String sql = "SELECT PARSE FROM SYSTEM_.SYS_VIEW_PARSE_ WHERE VIEW_ID = ? ORDER BY SEQ_NO";
        try (PreparedStatement ps = conn().prepareStatement(sql)) {
            ps.setLong(1, viewId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String chunk = rs.getString(1);
                    if (chunk != null) sb.append(chunk);
                }
            }
        } catch (SQLException e) {
            log.debug("Could not get view source for VIEW_ID={}: {}", viewId, e.getMessage());
            softFailures++;
        }
        return sb.toString();
    }
}

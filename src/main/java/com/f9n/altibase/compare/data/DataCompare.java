package com.f9n.altibase.compare.data;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * The comparison itself:
 *
 * <ol>
 *   <li>list the tables of both sides and run {@code SELECT COUNT(1)} on each, the two sides in parallel;
 *   <li>report tables that are on one side only and tables whose counts differ;
 *   <li>for every table with more than {@code rowCompareMinCount} rows (on either side), compare the
 *       rows themselves: both sides sorted by primary key and merged in one pass.
 * </ol>
 *
 * Only SELECT statements are issued.
 */
public final class DataCompare {

    private static final Logger log = LoggerFactory.getLogger(DataCompare.class);

    private final Catalog catalog;
    private final DataOptions options;

    public DataCompare(Catalog catalog, DataOptions options) {
        this.catalog = catalog;
        this.options = options;
    }

    public Report run(Connection source, Connection target, String sourceLabel, String targetLabel)
            throws SQLException, InterruptedException {
        Instant start = Instant.now();

        List<TableRef> listedOnSource = select(catalog.listTables(source, options.schemas));
        List<TableRef> listedOnTarget = select(catalog.listTables(target, options.schemas));

        Replications sourceRepl = readReplications(source, "source");
        Replications targetRepl = readReplications(target, "target");
        if (options.replicatedOnly) {
            if (sourceRepl == null || targetRepl == null) {
                throw new SQLException("--replicated-only needs the replication meta tables "
                        + "(SYSTEM_.SYS_REPL_ITEMS_, SYSTEM_.SYS_REPLICATIONS_), which could not be read on both servers");
            }
            listedOnSource = inReplication(listedOnSource, sourceRepl, targetRepl);
            listedOnTarget = inReplication(listedOnTarget, sourceRepl, targetRepl);
            log.info("--replicated-only: " + listedOnSource.size() + " table(s) on the source and " + listedOnTarget.size()
                    + " on the target are in a replication.");
        }
        List<TableRef> sourceTables = listedOnSource;
        List<TableRef> targetTables = listedOnTarget;
        Set<TableRef> onSource = new HashSet<>(sourceTables);
        Set<TableRef> onTarget = new HashSet<>(targetTables);
        Set<TableRef> all = new TreeSet<>(sourceTables);
        all.addAll(targetTables);
        log.info("Found " + sourceTables.size() + " table(s) on the source and " + targetTables.size()
                + " on the target; " + all.size() + " to compare.");

        log.info("Counting rows (count(1)) on both sides...");
        Counts sourceCounts;
        Counts targetCounts;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Counts> fs = pool.submit(() -> count(source, "source", sourceTables));
            Future<Counts> ft = pool.submit(() -> count(target, "target", targetTables));
            try {
                sourceCounts = fs.get();
                targetCounts = ft.get();
            } catch (ExecutionException e) {
                throw new IllegalStateException(e.getCause());
            }
        } finally {
            pool.shutdownNow();
        }

        List<TableResult> results = new ArrayList<>();
        for (TableRef t : all) {
            TableResult r = summarizeCounts(t, onSource.contains(t), onTarget.contains(t), sourceCounts, targetCounts);
            if (sourceRepl != null && targetRepl != null) {
                r.sourceReplication = sourceRepl.of(t);
                r.targetReplication = targetRepl.of(t);
            }
            results.add(r);
        }

        FixScript.Summary fixSummary = null;
        if (options.rowCompare) {
            long eligible = results.stream().filter(this::eligibleForRows).count();
            log.info("Comparing rows of " + eligible + " table(s) (count > " + options.rowCompareMinCount
                    + (options.onlyDiffering ? ", counts differ" : "") + ")...");
            try (FixScript script = openFixScript(sourceLabel, targetLabel)) {
                int n = 0;
                for (TableResult r : results) {
                    if (!eligibleForRows(r)) {
                        r.rowCompareSkipped = skipReason(r);
                        continue;
                    }
                    log.info("  [" + (++n) + "/" + eligible + "] " + r.table.display());
                    r.rows = compareRows(source, target, r, script);
                }
                if (script != null) {
                    script.setNotCovered(notCovered(results));
                    fixSummary = closeScript(script);
                }
            } catch (IOException e) {
                throw new CompareException("fix script " + options.fixSql + ": " + e.getMessage(), e);
            }
        } else {
            results.forEach(r -> r.rowCompareSkipped = "row compare disabled (--no-row-compare)");
        }

        Report report = new Report(sourceLabel, targetLabel, options, start, results);
        report.fix = fixSummary;
        report.duration = Duration.between(start, Instant.now());
        return report;
    }

    /** The replication definitions of one server, or null (with a warning) when they cannot be read. */
    private static Replications readReplications(Connection c, String side) {
        try {
            Replications r = Replications.read(c);
            log.info("Replication on the " + side + ": " + r.tableCount() + " table(s) in a replication.");
            return r;
        } catch (SQLException e) {
            log.warn("Cannot read the replication meta tables on the " + side + " (" + e.getMessage()
                    + "); the report will not say which tables are replicated.");
            return null;
        }
    }

    private static List<TableRef> inReplication(List<TableRef> tables, Replications source, Replications target) {
        List<TableRef> out = new ArrayList<>();
        for (TableRef t : tables) {
            if (source.contains(t) || target.contains(t)) {
                out.add(t);
            }
        }
        return out;
    }

    private FixScript openFixScript(String sourceLabel, String targetLabel) throws IOException {
        if (options.fixSql == null) {
            return null;
        }
        log.info("Writing the fix script to " + options.fixSql + " (it holds row values).");
        return new FixScript(options.fixSql, sourceLabel, targetLabel);
    }

    private static FixScript.Summary closeScript(FixScript script) throws IOException {
        script.close();
        FixScript.Summary summary = script.summary();
        log.info("Fix script: " + summary.deletes() + " delete(s), " + summary.updates() + " update(s), "
                + summary.inserts() + " insert(s)" + (summary.notGenerated() > 0 ? ", " + summary.notGenerated() + " not generated" : "") + ".");
        return summary;
    }

    /** What the fix script leaves alone: tables on one server only, and tables whose rows could not be compared. */
    private static List<String> notCovered(List<TableResult> results) {
        List<String> out = new ArrayList<>();
        for (TableResult r : results) {
            if (r.status == TableResult.Status.MISSING_IN_TARGET) {
                out.add(r.table.display() + " does not exist on the target (create it first)");
            } else if (r.status == TableResult.Status.MISSING_IN_SOURCE) {
                out.add(r.table.display() + " exists only on the target (nothing to copy from the source)");
            } else if (r.failed()) {
                out.add(r.table.display() + " could not be compared");
            } else if (r.countsDiffer() && r.rows == null) {
                out.add(r.table.display() + " has different counts but was not row compared (" + r.rowCompareSkipped + ")");
            }
        }
        return out;
    }

    private List<TableRef> select(List<TableRef> tables) {
        List<TableRef> out = new ArrayList<>();
        for (TableRef t : tables) {
            if (options.tableSelected(t)) {
                out.add(t);
            }
        }
        return out;
    }

    // ---- count(1) -------------------------------------------------------

    private static final class Counts {
        final Map<TableRef, Long> counts = new HashMap<>();
        final Map<TableRef, String> errors = new HashMap<>();
    }

    private Counts count(Connection c, String side, List<TableRef> tables) {
        Counts out = new Counts();
        for (TableRef t : tables) {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(Sql.countQuery(t))) {
                rs.next();
                out.counts.put(t, rs.getLong(1));
                log.debug("  " + side + " " + t.display() + " = " + out.counts.get(t));
            } catch (SQLException e) {
                out.errors.put(t, side + ": " + e.getMessage());
            }
        }
        return out;
    }

    private static TableResult summarizeCounts(TableRef t, boolean onSource, boolean onTarget, Counts s, Counts g) {
        TableResult r = new TableResult(t);
        r.sourceCount = s.counts.get(t);
        r.targetCount = g.counts.get(t);
        List<String> errors = new ArrayList<>();
        if (s.errors.containsKey(t)) {
            errors.add(s.errors.get(t));
        }
        if (g.errors.containsKey(t)) {
            errors.add(g.errors.get(t));
        }
        if (!errors.isEmpty()) {
            r.status = TableResult.Status.ERROR;
            r.error = String.join("; ", errors);
        } else if (!onTarget) {
            r.status = TableResult.Status.MISSING_IN_TARGET;
        } else if (!onSource) {
            r.status = TableResult.Status.MISSING_IN_SOURCE;
        } else if (!r.sourceCount.equals(r.targetCount)) {
            r.status = TableResult.Status.COUNT_MISMATCH;
        }
        return r;
    }

    // ---- which tables get a row compare ---------------------------------

    private boolean eligibleForRows(TableResult r) {
        if (r.sourceCount == null || r.targetCount == null) {
            return false; // missing on a side, or the count failed
        }
        if (options.fixSql != null && !r.sourceCount.equals(r.targetCount)) {
            return true; // a table with different counts is what the fix script is for, however small it is
        }
        if (Math.max(r.sourceCount, r.targetCount) <= options.rowCompareMinCount) {
            return false;
        }
        return !options.onlyDiffering || !r.sourceCount.equals(r.targetCount);
    }

    private String skipReason(TableResult r) {
        if (r.sourceCount == null || r.targetCount == null) {
            return r.status == TableResult.Status.ERROR ? "count failed" : "table is not on both sides";
        }
        if (Math.max(r.sourceCount, r.targetCount) <= options.rowCompareMinCount) {
            return "count(1) <= " + options.rowCompareMinCount;
        }
        return "counts are equal (--only-differing)";
    }

    // ---- row based compare ----------------------------------------------

    private TableResult.Rows compareRows(Connection source, Connection target, TableResult r, FixScript script) {
        TableResult.Rows rows = new TableResult.Rows();
        long start = System.currentTimeMillis();
        FixScript.TableScript fix = null;
        try {
            Plan plan = plan(source, target, r.table);
            rows.keyColumns = plan.columns.subList(0, plan.keyColumns);
            rows.keyIsPrimaryKey = plan.keyIsPrimaryKey;
            rows.comparedColumns = plan.columns;
            rows.skippedColumns = plan.skipped;
            rows.sourceOnlyColumns = plan.sourceOnly;
            rows.targetOnlyColumns = plan.targetOnly;
            if (script != null) {
                fix = script.table(r.table, plan.infos, plan.keyColumns, plan.keyIsPrimaryKey, plan.skipped, plan.targetOnly);
            }

            String sql = Sql.rowQuery(r.table, plan.columns, plan.keyColumns);
            log.debug("    " + sql);
            MergeComparer.Result result;
            FixScript.TableScript listener = fix;
            try (ResultSetRows s = new ResultSetRows(source, sql, plan.columns.size(), plan.keyColumns,
                    options.fetchSize, r.table.display() + " (source)");
                    ResultSetRows t = new ResultSetRows(target, sql, plan.columns.size(), plan.keyColumns,
                            options.fetchSize, r.table.display() + " (target)")) {
                result = MergeComparer.compare(s, t, plan.keyColumns, options.maxDiffsPerTable,
                        listener == null ? null : listener::add);
            }
            if (fix != null) {
                fix.commit();
                fix = null;
            }
            rows.onlyInSource = result.onlyInSource;
            rows.onlyInTarget = result.onlyInTarget;
            rows.changed = result.changed;
            rows.sourceRowsRead = result.sourceRowsRead;
            rows.targetRowsRead = result.targetRowsRead;
            rows.truncated = result.truncated;
            rows.listLimited = result.listLimited;
            for (MergeComparer.RowDiff d : result.diffs) {
                rows.diffs.add(view(d, plan));
            }
        } catch (CompareException | SQLException | IOException | UncheckedIOException e) {
            rows.error = e.getMessage();
        } finally {
            if (fix != null) {
                fix.discard(); // the table did not finish: no half-written statements
            }
            rows.millis = System.currentTimeMillis() - start;
        }
        return rows;
    }

    /** Which columns are compared and which of them are the key. */
    private static final class Plan {
        /** Key columns first, then the rest; both sides are selected in this order. */
        List<String> columns = new ArrayList<>();
        /** The catalog entries of {@link #columns}, in the same order. */
        List<Catalog.ColumnInfo> infos = new ArrayList<>();
        int keyColumns;
        boolean keyIsPrimaryKey;
        List<String> skipped = new ArrayList<>();
        List<String> sourceOnly = new ArrayList<>();
        List<String> targetOnly = new ArrayList<>();
    }

    private Plan plan(Connection source, Connection target, TableRef table) throws SQLException {
        List<Catalog.ColumnInfo> sourceColumns = catalog.columns(source, table);
        List<Catalog.ColumnInfo> targetColumns = catalog.columns(target, table);
        Map<String, String> targetByUpper = new LinkedHashMap<>();
        for (Catalog.ColumnInfo c : targetColumns) {
            targetByUpper.put(c.name().toUpperCase(Locale.ROOT), c.name());
        }

        Plan plan = new Plan();
        List<String> common = new ArrayList<>();
        Set<String> sourceUpper = new HashSet<>();
        for (Catalog.ColumnInfo c : sourceColumns) {
            String upper = c.name().toUpperCase(Locale.ROOT);
            sourceUpper.add(upper);
            if (!targetByUpper.containsKey(upper)) {
                plan.sourceOnly.add(c.name());
            } else if (!c.comparable()) {
                plan.skipped.add(c.name());
            } else {
                common.add(c.name());
            }
        }
        for (Catalog.ColumnInfo c : targetColumns) {
            if (!sourceUpper.contains(c.name().toUpperCase(Locale.ROOT))) {
                plan.targetOnly.add(c.name());
            }
        }
        if (common.isEmpty()) {
            throw new CompareException("no comparable column is on both sides");
        }

        // Selected by source spelling; the same name must resolve on the target, which
        // is true when the spelling matches. A case-only difference is rare, so it is an error.
        for (String c : common) {
            if (!targetByUpper.get(c.toUpperCase(Locale.ROOT)).equals(c)) {
                throw new CompareException("column " + c + " is spelled differently on the target ("
                        + targetByUpper.get(c.toUpperCase(Locale.ROOT)) + ")");
            }
        }

        List<String> pk = catalog.primaryKey(source, table);
        if (!pk.isEmpty() && common.containsAll(pk)) {
            plan.keyIsPrimaryKey = true;
            plan.keyColumns = pk.size();
            plan.columns.addAll(pk);
            for (String c : common) {
                if (!pk.contains(c)) {
                    plan.columns.add(c);
                }
            }
        } else {
            // No usable primary key: the whole row is the key, so rows are matched by content
            // and only "in source only" / "in target only" can be told apart.
            plan.keyColumns = common.size();
            plan.columns.addAll(common);
        }
        Map<String, Catalog.ColumnInfo> byName = new HashMap<>();
        for (Catalog.ColumnInfo c : sourceColumns) {
            byName.put(c.name(), c);
        }
        for (String c : plan.columns) {
            plan.infos.add(byName.get(c));
        }
        return plan;
    }

    private TableResult.RowDiffView view(MergeComparer.RowDiff d, Plan plan) {
        Object[] row = d.source() != null ? d.source() : d.target();
        String key = describeKey(row, plan);
        switch (d.kind()) {
            case ONLY_IN_SOURCE:
                return new TableResult.RowDiffView("only in source", key, List.of());
            case ONLY_IN_TARGET:
                return new TableResult.RowDiffView("only in target", key, List.of());
            default:
                List<TableResult.ColumnChange> changes = new ArrayList<>();
                for (int i = plan.keyColumns; i < plan.columns.size(); i++) {
                    if (!ValueComparator.equal(d.source()[i], d.target()[i])) {
                        changes.add(options.showValues
                                ? new TableResult.ColumnChange(plan.columns.get(i),
                                        Render.value(d.source()[i]), Render.value(d.target()[i]))
                                : new TableResult.ColumnChange(plan.columns.get(i), null, null));
                    }
                }
                return new TableResult.RowDiffView("changed", key, changes);
        }
    }

    /**
     * A primary key identifies the row; values are shown. Without one, the key would be the
     * whole row, so a short digest is shown instead, unless --show-values asks for the values.
     */
    private String describeKey(Object[] row, Plan plan) {
        if (!plan.keyIsPrimaryKey && !options.showValues) {
            return "row#" + digest(row);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < plan.keyColumns; i++) {
            if (i > 0) {
                sb.append(", ");
            }
            sb.append(plan.columns.get(i)).append('=').append(Render.value(row[i]));
        }
        return sb.toString();
    }

    private static String digest(Object[] row) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Object v : row) {
                md.update(Render.value(v).getBytes(StandardCharsets.UTF_8));
                md.update((byte) 0x1f);
            }
            byte[] h = md.digest();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) {
                sb.append(String.format("%02x", h[i]));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

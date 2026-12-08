package com.f9n.altibase.compare.data;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Renders a {@link Report}. Every format states the total the same way, so
 * platform-cli can read it from any of them: text {@code Total differences: N},
 * markdown {@code **N differences:**}, json {@code "summary": { "total": N}.
 */
public final class ReportWriter {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ISO_INSTANT;

    private ReportWriter() {}

    public static String render(Report report) {
        return switch (report.options.format) {
            case TEXT -> text(report);
            case MARKDOWN -> markdown(report);
            case JSON -> json(report);
        };
    }

    // ---- text -----------------------------------------------------------

    static String text(Report r) {
        StringBuilder sb = new StringBuilder();
        sb.append("Altibase data compare\n");
        sb.append("Source:  ").append(r.sourceLabel).append('\n');
        sb.append("Target:  ").append(r.targetLabel).append('\n');
        sb.append("Schemas: ").append(r.options.schemaDescription()).append('\n');
        sb.append("Tables:  ").append(r.tables.size()).append(" compared, ")
                .append(r.rowComparedTables()).append(" row compared\n");
        sb.append("Started: ").append(TIME.format(r.startedAt.atOffset(ZoneOffset.UTC))).append(", took ")
                .append(r.duration.toSeconds()).append("s\n");

        List<TableResult> counts = r.tables.stream().filter(TableResult::countsDiffer).toList();
        sb.append("\ncount(1) differences (").append(counts.size()).append("):\n");
        for (TableResult t : counts) {
            sb.append("  ").append(t.table.display()).append("  ").append(countLine(t)).append(replicationTag(t)).append('\n');
        }

        List<TableResult> rowDiffs = r.tables.stream().filter(t -> t.rows != null && t.rows.error == null && t.rows.total() > 0).toList();
        sb.append("\nRow differences (").append(rowDiffs.size()).append(" table(s)):\n");
        for (TableResult t : rowDiffs) {
            TableResult.Rows rows = t.rows;
            sb.append("  ").append(t.table.display()).append("  key=(").append(String.join(", ", rows.keyColumns)).append(")")
                    .append(rows.keyIsPrimaryKey ? " [primary key]" : " [whole row, no primary key]")
                    .append(replicationTag(t)).append('\n');
            sb.append("    only in source: ").append(rows.onlyInSource)
                    .append(", only in target: ").append(rows.onlyInTarget)
                    .append(", changed: ").append(rows.changed)
                    .append(rows.truncated ? "  (stopped at the limit; there may be more)" : "")
                    .append(rows.listLimited ? "  (the first " + rows.diffs.size() + " are listed below)" : "").append('\n');
            sb.append(notes(rows, "    "));
            for (TableResult.RowDiffView d : rows.diffs) {
                sb.append("    ").append(String.format("%-15s", d.kind())).append(' ').append(d.key()).append('\n');
                for (TableResult.ColumnChange c : d.changes()) {
                    sb.append("      ").append(c.column());
                    if (c.source() != null) {
                        sb.append(": ").append(c.source()).append(" -> ").append(c.target());
                    }
                    sb.append('\n');
                }
            }
        }

        List<TableResult> failed = r.tables.stream().filter(TableResult::failed).toList();
        sb.append("\nErrors (").append(failed.size()).append("):\n");
        for (TableResult t : failed) {
            sb.append("  ").append(t.table.display()).append("  ").append(errorText(t)).append('\n');
        }

        if (r.replicationKnown()) {
            sb.append("\nReplication: ").append(r.differingInReplication()).append(" differing table(s) are in a replication, ")
                    .append(r.differingOutsideReplication()).append(" are not (Altibase replicates only tables with a primary key).\n");
        }
        if (r.fix != null) {
            sb.append("\nFix script: ").append(fixLine(r.fix)).append('\n');
        }

        sb.append("\nTotal differences: ").append(r.totalDifferences()).append('\n');
        return sb.toString();
    }

    /** {@code [replication: source=R1, target=R1]}, {@code [not in a replication]}, or nothing when unknown. */
    private static String replicationTag(TableResult t) {
        if (!t.replicationKnown()) {
            return "";
        }
        if (!t.replicated()) {
            return "  [not in a replication]";
        }
        return "  [replication: source=" + Replications.describe(t.sourceReplication)
                + ", target=" + Replications.describe(t.targetReplication) + "]";
    }

    private static String fixLine(FixScript.Summary f) {
        return f.path() + " (" + f.deletes() + " delete, " + f.updates() + " update, " + f.inserts() + " insert in "
                + f.tables() + " table(s)" + (f.notGenerated() > 0 ? "; " + f.notGenerated() + " difference(s) not generated" : "")
                + "; it holds row values)";
    }

    private static String notes(TableResult.Rows rows, String indent) {
        StringBuilder sb = new StringBuilder();
        if (!rows.skippedColumns.isEmpty()) {
            sb.append(indent).append("not compared (LOB/spatial): ").append(String.join(", ", rows.skippedColumns)).append('\n');
        }
        if (!rows.sourceOnlyColumns.isEmpty()) {
            sb.append(indent).append("columns only on the source: ").append(String.join(", ", rows.sourceOnlyColumns)).append('\n');
        }
        if (!rows.targetOnlyColumns.isEmpty()) {
            sb.append(indent).append("columns only on the target: ").append(String.join(", ", rows.targetOnlyColumns)).append('\n');
        }
        return sb.toString();
    }

    private static String countLine(TableResult t) {
        return switch (t.status) {
            case MISSING_IN_TARGET -> "missing in target (source has " + t.sourceCount + " row(s))";
            case MISSING_IN_SOURCE -> "missing in source (target has " + t.targetCount + " row(s))";
            default -> "source=" + t.sourceCount + " target=" + t.targetCount
                    + " (" + signed(t.targetCount - t.sourceCount) + ")";
        };
    }

    private static String signed(long n) {
        return n > 0 ? "+" + n : String.valueOf(n);
    }

    private static String errorText(TableResult t) {
        StringBuilder sb = new StringBuilder();
        if (t.error != null) {
            sb.append(t.error);
        }
        if (t.rows != null && t.rows.error != null) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append("row compare: ").append(t.rows.error);
        }
        return sb.toString();
    }

    // ---- markdown -------------------------------------------------------

    static String markdown(Report r) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Altibase data compare\n\n");
        sb.append("| | |\n|---|---|\n");
        sb.append("| Source | ").append(cell(r.sourceLabel)).append(" |\n");
        sb.append("| Target | ").append(cell(r.targetLabel)).append(" |\n");
        sb.append("| Schemas | ").append(cell(r.options.schemaDescription())).append(" |\n");
        sb.append("| Tables compared | ").append(r.tables.size()).append(" (").append(r.rowComparedTables()).append(" row compared) |\n");
        sb.append("| Started | ").append(TIME.format(r.startedAt.atOffset(ZoneOffset.UTC))).append(", took ")
                .append(r.duration.toSeconds()).append("s |\n\n");
        sb.append("**").append(r.totalDifferences()).append(" differences:**\n\n");
        if (r.replicationKnown()) {
            sb.append(r.differingInReplication()).append(" differing table(s) are in a replication, ")
                    .append(r.differingOutsideReplication()).append(" are not (Altibase replicates only tables with a primary key).\n\n");
        }
        if (r.fix != null) {
            sb.append("Fix script: ").append(cell(fixLine(r.fix))).append("\n\n");
        }

        List<TableResult> counts = r.tables.stream().filter(TableResult::countsDiffer).toList();
        sb.append("## count(1) differences (").append(counts.size()).append(")\n\n");
        if (!counts.isEmpty()) {
            boolean repl = r.replicationKnown();
            sb.append("| Table | Source | Target | Difference |").append(repl ? " Replication |" : "").append("\n|---|---:|---:|---|")
                    .append(repl ? "---|" : "").append('\n');
            for (TableResult t : counts) {
                sb.append("| ").append(cell(t.table.display())).append(" | ")
                        .append(t.sourceCount == null ? "-" : t.sourceCount).append(" | ")
                        .append(t.targetCount == null ? "-" : t.targetCount).append(" | ")
                        .append(switch (t.status) {
                            case MISSING_IN_TARGET -> "missing in target";
                            case MISSING_IN_SOURCE -> "missing in source";
                            default -> signed(t.targetCount - t.sourceCount);
                        }).append(" |").append(repl ? " " + cell(replicationText(t)) + " |" : "").append('\n');
            }
            sb.append('\n');
        }

        List<TableResult> rowDiffs = r.tables.stream().filter(t -> t.rows != null && t.rows.error == null && t.rows.total() > 0).toList();
        sb.append("## Row differences (").append(rowDiffs.size()).append(" table(s))\n\n");
        for (TableResult t : rowDiffs) {
            TableResult.Rows rows = t.rows;
            sb.append("### ").append(t.table.display()).append("\n\n");
            sb.append("Key: ").append(String.join(", ", rows.keyColumns))
                    .append(rows.keyIsPrimaryKey ? " (primary key)" : " (whole row, no primary key)").append("\n\n");
            if (t.replicationKnown()) {
                sb.append("Replication: ").append(replicationText(t)).append("\n\n");
            }
            sb.append("Only in source: ").append(rows.onlyInSource).append(", only in target: ").append(rows.onlyInTarget)
                    .append(", changed: ").append(rows.changed)
                    .append(rows.truncated ? " (stopped at the limit; there may be more)" : "")
                    .append(rows.listLimited ? " (the first " + rows.diffs.size() + " are listed below)" : "").append("\n\n");
            sb.append(notes(rows, "- ")).append(notes(rows, "").isEmpty() ? "" : "\n");
            sb.append("| Difference | Key | Columns |\n|---|---|---|\n");
            for (TableResult.RowDiffView d : rows.diffs) {
                String cols = d.changes().stream()
                        .map(c -> c.source() == null ? c.column() : c.column() + ": " + c.source() + " -> " + c.target())
                        .collect(Collectors.joining(", "));
                sb.append("| ").append(d.kind()).append(" | ").append(cell(d.key())).append(" | ").append(cell(cols)).append(" |\n");
            }
            sb.append('\n');
        }

        List<TableResult> failed = r.tables.stream().filter(TableResult::failed).toList();
        sb.append("## Errors (").append(failed.size()).append(")\n\n");
        for (TableResult t : failed) {
            sb.append("- ").append(t.table.display()).append(": ").append(errorText(t)).append('\n');
        }
        return sb.toString();
    }

    private static String replicationText(TableResult t) {
        return t.replicated()
                ? "source: " + Replications.describe(t.sourceReplication) + "; target: " + Replications.describe(t.targetReplication)
                : "not in a replication";
    }

    private static String cell(String s) {
        return s.replace("|", "\\|").replace("\n", " ");
    }

    // ---- json -----------------------------------------------------------

    static final int JSON_VERSION = 1;
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create();

    static String json(Report r) {
        JsonObject root = new JsonObject();
        root.addProperty("format", "altibase-data-compare");
        root.addProperty("version", JSON_VERSION);
        root.addProperty("source", r.sourceLabel);
        root.addProperty("target", r.targetLabel);
        root.addProperty("schemas", r.options.schemaDescription());
        root.addProperty("startedAt", TIME.format(r.startedAt.atOffset(ZoneOffset.UTC)));
        root.addProperty("durationSeconds", r.duration.toSeconds());

        JsonObject summary = new JsonObject();
        summary.addProperty("total", r.totalDifferences());
        summary.addProperty("tablesCompared", r.tables.size());
        summary.addProperty("countMismatches", r.countMismatches());
        summary.addProperty("missingInTarget", r.missingInTarget());
        summary.addProperty("missingInSource", r.missingInSource());
        summary.addProperty("rowComparedTables", r.rowComparedTables());
        summary.addProperty("rowDifferingTables", r.rowDifferingTables());
        summary.addProperty("failedTables", r.failedTables());
        if (r.replicationKnown()) {
            summary.addProperty("differingInReplication", r.differingInReplication());
            summary.addProperty("differingOutsideReplication", r.differingOutsideReplication());
        }
        root.add("summary", summary);
        if (r.fix != null) {
            JsonObject fix = new JsonObject();
            fix.addProperty("path", r.fix.path().toString());
            fix.addProperty("tables", r.fix.tables());
            fix.addProperty("deletes", r.fix.deletes());
            fix.addProperty("updates", r.fix.updates());
            fix.addProperty("inserts", r.fix.inserts());
            fix.addProperty("notGenerated", r.fix.notGenerated());
            root.add("fixScript", fix);
        }

        JsonArray tables = new JsonArray();
        for (TableResult t : r.tables) {
            JsonObject o = new JsonObject();
            o.addProperty("schema", t.table.schema());
            o.addProperty("table", t.table.name());
            o.addProperty("status", t.status.name());
            o.addProperty("sourceCount", t.sourceCount);
            o.addProperty("targetCount", t.targetCount);
            if (t.error != null) {
                o.addProperty("error", t.error);
            }
            if (t.rowCompareSkipped != null) {
                o.addProperty("rowCompareSkipped", t.rowCompareSkipped);
            }
            if (t.replicationKnown()) {
                JsonObject repl = new JsonObject();
                repl.add("source", replicationJson(t.sourceReplication));
                repl.add("target", replicationJson(t.targetReplication));
                o.add("replication", repl);
            }
            if (t.rows != null) {
                o.add("rows", rowsJson(t.rows));
            }
            tables.add(o);
        }
        root.add("tables", tables);
        return GSON.toJson(root) + "\n";
    }

    private static JsonArray replicationJson(List<Replications.Item> items) {
        JsonArray a = new JsonArray();
        for (Replications.Item i : items) {
            JsonObject o = new JsonObject();
            o.addProperty("name", i.replication());
            o.addProperty("started", i.started());
            o.addProperty("partial", i.partial());
            a.add(o);
        }
        return a;
    }

    private static JsonObject rowsJson(TableResult.Rows rows) {
        JsonObject o = new JsonObject();
        o.add("keyColumns", strings(rows.keyColumns));
        o.addProperty("keyIsPrimaryKey", rows.keyIsPrimaryKey);
        o.add("skippedColumns", strings(rows.skippedColumns));
        o.add("sourceOnlyColumns", strings(rows.sourceOnlyColumns));
        o.add("targetOnlyColumns", strings(rows.targetOnlyColumns));
        o.addProperty("onlyInSource", rows.onlyInSource);
        o.addProperty("onlyInTarget", rows.onlyInTarget);
        o.addProperty("changed", rows.changed);
        o.addProperty("sourceRowsRead", rows.sourceRowsRead);
        o.addProperty("targetRowsRead", rows.targetRowsRead);
        o.addProperty("truncated", rows.truncated);
        o.addProperty("listLimited", rows.listLimited);
        o.addProperty("millis", rows.millis);
        if (rows.error != null) {
            o.addProperty("error", rows.error);
        }
        JsonArray diffs = new JsonArray();
        for (TableResult.RowDiffView d : rows.diffs) {
            JsonObject dj = new JsonObject();
            dj.addProperty("kind", d.kind());
            dj.addProperty("key", d.key());
            JsonArray cols = new JsonArray();
            for (TableResult.ColumnChange c : d.changes()) {
                JsonObject cj = new JsonObject();
                cj.addProperty("column", c.column());
                if (c.source() != null) {
                    cj.addProperty("source", c.source());
                    cj.addProperty("target", c.target());
                }
                cols.add(cj);
            }
            dj.add("columns", cols);
            diffs.add(dj);
        }
        o.add("differences", diffs);
        return o;
    }

    private static JsonArray strings(List<String> values) {
        JsonArray a = new JsonArray();
        values.forEach(a::add);
        return a;
    }
}

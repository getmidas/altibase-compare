package com.f9n.altibase.compare.data;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Writes the SQL that makes the <em>target</em> rows equal the <em>source</em> rows, for the
 * rows the row compare found different:
 *
 * <ul>
 *   <li>a row only in the target is {@code DELETE}d;
 *   <li>a changed row is {@code UPDATE}d to the source values;
 *   <li>a row only in the source is {@code INSERT}ed.
 * </ul>
 *
 * Per table the order is deletes, updates, inserts, then a {@code COMMIT}, so a stale target row
 * does not block an insert through some other unique index. The script is only written, never
 * run: the compare connections are read-only. It contains row values, so the file is created
 * readable by its owner only.
 *
 * <p>Statements stream to temporary files next to the script (owner-only too), so a table with
 * millions of differences does not have to fit in memory.
 */
public final class FixScript implements AutoCloseable {

    /** What was written; {@code notGenerated} counts differences that could not be turned into SQL. */
    public record Summary(Path path, int tables, long inserts, long updates, long deletes, long notGenerated) {

        public long statements() {
            return inserts + updates + deletes;
        }
    }

    private final Path path;
    private final Path tempDir;
    private final Writer out;
    private final List<Path> temps = new ArrayList<>();
    private List<String> notCovered = List.of();
    private int tables;
    private long inserts;
    private long updates;
    private long deletes;
    private long notGenerated;
    private boolean closed;

    public FixScript(Path path, String sourceLabel, String targetLabel) throws IOException {
        this.path = path;
        Path absolute = path.toAbsolutePath();
        this.tempDir = absolute.getParent();
        Files.createDirectories(tempDir);
        createPrivate(absolute);
        this.out = new BufferedWriter(Files.newBufferedWriter(absolute, StandardCharsets.UTF_8));
        header(sourceLabel, targetLabel);
    }

    private void header(String sourceLabel, String targetLabel) throws IOException {
        line("-- altibase-compare fix script, generated " + Instant.now());
        line("--");
        line("-- Run it on the TARGET (" + targetLabel + "). It makes the target rows equal the SOURCE (" + sourceLabel + "):");
        line("--   rows only in the target are DELETEd, changed rows are UPDATEd, rows only in the source are INSERTed.");
        line("-- It was NOT run by the tool. Review it first; it holds row values and may hold customer data.");
        line("-- Use a UTF-8 client (for iSQL: a UTF-8 locale) so non-ASCII text arrives unchanged.");
        line("--");
        line("-- Replication: DML on a replicated table is sent on to the peer. This session is switched off from");
        line("-- replication so the repair stays on this node; delete the next line if the changes should replicate.");
        line("ALTER SESSION SET REPLICATION = NONE;");
        line("");
    }

    /** Tables the script cannot cover (for example a table that does not exist on the target). */
    public void setNotCovered(List<String> lines) {
        this.notCovered = List.copyOf(lines);
    }

    /**
     * Starts the statements for one table.
     *
     * @param columns the compared columns, key columns first
     * @param skipped columns the compare left out (LOB, spatial): rows cannot be copied without them
     */
    public TableScript table(TableRef table, List<Catalog.ColumnInfo> columns, int keyColumns, boolean keyIsPrimaryKey,
            List<String> skipped, List<String> targetOnly) {
        return new TableScript(table, columns, keyColumns, keyIsPrimaryKey, skipped, targetOnly);
    }

    public Summary summary() {
        return new Summary(path, tables, inserts, updates, deletes, notGenerated);
    }

    @Override
    public void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            line("-- Summary: " + deletes + " delete(s), " + updates + " update(s), " + inserts + " insert(s) in "
                    + tables + " table(s)" + (notGenerated > 0 ? "; " + notGenerated + " difference(s) NOT generated, see the notes above" : ""));
            for (String n : notCovered) {
                line("-- Not covered: " + n);
            }
            line("ALTER SESSION SET REPLICATION = DEFAULT;");
        } finally {
            try {
                out.close();
            } finally {
                for (Path t : temps) {
                    Files.deleteIfExists(t);
                }
            }
        }
    }

    private void line(String s) throws IOException {
        out.write(s);
        out.write('\n');
    }

    private static void createPrivate(Path file) throws IOException {
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (FileAlreadyExistsException e) {
            restrict(file); // the file is truncated and rewritten below
        } catch (UnsupportedOperationException e) {
            if (!Files.exists(file)) {
                Files.createFile(file); // no POSIX permissions on this file system
            }
        }
    }

    private static void restrict(Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // no POSIX permissions on this file system
        }
    }

    private Path tempFile() throws IOException {
        Path t;
        try {
            t = Files.createTempFile(tempDir, ".altibase-fix-", ".part",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            t = Files.createTempFile(tempDir, ".altibase-fix-", ".part");
        }
        temps.add(t);
        return t;
    }

    /** One table's statements; {@link #commit()} appends them to the script, {@link #discard()} drops them. */
    public final class TableScript {

        private final TableRef table;
        private final List<Catalog.ColumnInfo> columns;
        private final int keyColumns;
        private final boolean keyIsPrimaryKey;
        private final List<String> skipped;
        private final List<String> targetOnly;
        private final Part deletePart = new Part();
        private final Part updatePart = new Part();
        private final Part insertPart = new Part();
        private long del;
        private long upd;
        private long ins;
        private long lobInserts;
        private final List<String> problems = new ArrayList<>();
        private long problemCount;

        private TableScript(TableRef table, List<Catalog.ColumnInfo> columns, int keyColumns, boolean keyIsPrimaryKey,
                List<String> skipped, List<String> targetOnly) {
            this.table = table;
            this.columns = columns;
            this.keyColumns = keyColumns;
            this.keyIsPrimaryKey = keyIsPrimaryKey;
            this.skipped = skipped;
            this.targetOnly = targetOnly;
        }

        /** Called for every difference the merge finds. */
        public void add(MergeComparer.RowDiff d) {
            try {
                switch (d.kind()) {
                    case ONLY_IN_TARGET -> {
                        deletePart.write(delete(d.target()));
                        del++;
                    }
                    case CHANGED -> {
                        String sql = update(d.source(), d.target());
                        if (sql != null) {
                            updatePart.write(sql);
                            upd++;
                        }
                    }
                    case ONLY_IN_SOURCE -> {
                        if (!skipped.isEmpty()) {
                            lobInserts++;
                        } else {
                            insertPart.write(insert(d.source()));
                            ins++;
                        }
                    }
                }
            } catch (SqlLiteral.Unsupported e) {
                problemCount++;
                if (problems.size() < 5) {
                    problems.add(d.kind().name().toLowerCase(Locale.ROOT).replace('_', ' ') + ": " + e.getMessage());
                }
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        private String delete(Object[] row) {
            return "DELETE FROM " + table.quoted() + " WHERE " + where(row)
                    + (keyIsPrimaryKey ? "" : " AND ROWNUM <= 1") + ";";
        }

        /** Only the columns whose values differ; null when none does. */
        private String update(Object[] source, Object[] target) {
            StringBuilder set = new StringBuilder();
            for (int i = keyColumns; i < columns.size(); i++) {
                if (!ValueComparator.equal(source[i], target[i])) {
                    if (set.length() > 0) {
                        set.append(", ");
                    }
                    set.append(Sql.quote(columns.get(i).name())).append(" = ")
                            .append(SqlLiteral.of(source[i], columns.get(i).typeName()));
                }
            }
            if (set.length() == 0) {
                return null;
            }
            return "UPDATE " + table.quoted() + " SET " + set + " WHERE " + where(source) + ";";
        }

        private String insert(Object[] row) {
            StringBuilder values = new StringBuilder();
            for (int i = 0; i < columns.size(); i++) {
                if (i > 0) {
                    values.append(", ");
                }
                values.append(SqlLiteral.of(row[i], columns.get(i).typeName()));
            }
            List<String> names = columns.stream().map(Catalog.ColumnInfo::name).toList();
            return "INSERT INTO " + table.quoted() + " (" + Sql.quoteAll(names) + ") VALUES (" + values + ");";
        }

        private String where(Object[] row) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < keyColumns; i++) {
                if (i > 0) {
                    sb.append(" AND ");
                }
                String column = Sql.quote(columns.get(i).name());
                if (row[i] == null) {
                    sb.append(column).append(" IS NULL");
                } else {
                    sb.append(column).append(" = ").append(SqlLiteral.of(row[i], columns.get(i).typeName()));
                }
            }
            return sb.toString();
        }

        /** Appends this table's statements to the script. */
        public void commit() throws IOException {
            try {
                tables += (del + upd + ins > 0 || problemCount > 0 || lobInserts > 0) ? 1 : 0;
                if (del + upd + ins == 0 && problemCount == 0 && lobInserts == 0) {
                    return;
                }
                line("-- " + "=".repeat(70));
                line("-- " + table.display() + ": " + del + " delete(s), " + upd + " update(s), " + ins + " insert(s)");
                line("-- rows are matched on " + (keyIsPrimaryKey ? "the primary key" : "the whole row (the table has no primary key)"));
                if (!keyIsPrimaryKey && del > 0 && columns.subList(0, keyColumns).stream().anyMatch(c -> isFloating(c.typeName()))) {
                    line("-- WARNING: a floating point column is matched exactly in the DELETEs; check that each one removes a row.");
                }
                if (lobInserts > 0) {
                    line("-- " + lobInserts + " row(s) only in the source are NOT inserted: the table has columns this tool does not copy ("
                            + String.join(", ", skipped) + ").");
                    notGenerated += lobInserts;
                }
                if (ins > 0 && !targetOnly.isEmpty()) {
                    line("-- columns only on the target are left to their defaults: " + String.join(", ", targetOnly));
                }
                if (problemCount > 0) {
                    line("-- " + problemCount + " difference(s) NOT generated; value types that cannot be written as a literal:");
                    for (String p : problems) {
                        line("--   " + p);
                    }
                    notGenerated += problemCount;
                }
                deletePart.appendTo(out);
                updatePart.appendTo(out);
                insertPart.appendTo(out);
                line("COMMIT;");
                line("");
                deletes += del;
                updates += upd;
                inserts += ins;
            } finally {
                discard();
            }
        }

        /** Drops the statements, for example when the table could not be compared to the end. */
        public void discard() {
            deletePart.close();
            updatePart.close();
            insertPart.close();
        }

        private boolean isFloating(String typeName) {
            return typeName != null && (typeName.equalsIgnoreCase("DOUBLE") || typeName.equalsIgnoreCase("REAL"));
        }
    }

    /** A temporary file the statements of one kind go to until the table is finished. */
    private final class Part {
        private Path file;
        private BufferedWriter writer;

        void write(String statement) throws IOException {
            if (writer == null) {
                file = tempFile();
                writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
            }
            writer.write(statement);
            writer.write('\n');
        }

        void appendTo(Writer target) throws IOException {
            if (writer == null) {
                return;
            }
            writer.close();
            writer = null;
            try (BufferedReader r = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                char[] buf = new char[8192];
                int n;
                while ((n = r.read(buf)) > 0) {
                    target.write(buf, 0, n);
                }
            }
        }

        void close() {
            try {
                if (writer != null) {
                    writer.close();
                    writer = null;
                }
                if (file != null) {
                    Files.deleteIfExists(file);
                    temps.remove(file);
                    file = null;
                }
            } catch (IOException ignored) {
                // a leftover temp file is removed when the script is closed
            }
        }
    }
}

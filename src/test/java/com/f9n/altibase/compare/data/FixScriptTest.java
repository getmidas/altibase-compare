package com.f9n.altibase.compare.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FixScriptTest {

    @TempDir
    Path dir;

    private static Catalog.ColumnInfo col(String name, String type) {
        return new Catalog.ColumnInfo(name, java.sql.Types.VARCHAR, type, 1);
    }

    private static Object[] row(Object... v) {
        return v;
    }

    private static MergeComparer.RowDiff onlySource(Object... r) {
        return new MergeComparer.RowDiff(MergeComparer.Kind.ONLY_IN_SOURCE, r, null);
    }

    private static MergeComparer.RowDiff onlyTarget(Object... r) {
        return new MergeComparer.RowDiff(MergeComparer.Kind.ONLY_IN_TARGET, null, r);
    }

    private static MergeComparer.RowDiff changed(Object[] s, Object[] t) {
        return new MergeComparer.RowDiff(MergeComparer.Kind.CHANGED, s, t);
    }

    private List<String> statements(Path file) throws IOException {
        return Files.readAllLines(file, StandardCharsets.UTF_8).stream()
                .filter(l -> !l.isBlank() && !l.startsWith("--")).toList();
    }

    @Test
    void primaryKeyTableGetsDeleteUpdateInsertInThatOrder() throws Exception {
        Path file = dir.resolve("fix.sql");
        List<Catalog.ColumnInfo> cols = List.of(col("ID", "INTEGER"), col("NAME", "VARCHAR"), col("AMOUNT", "NUMERIC"));
        FixScript.Summary summary;
        try (FixScript script = new FixScript(file, "src", "tgt")) {
            FixScript.TableScript t = script.table(new TableRef("APP", "T"), cols, 1, true, List.of(), List.of());
            t.add(onlySource(1, "a'b", new java.math.BigDecimal("1.50")));
            t.add(changed(row(2, "b", new java.math.BigDecimal("2.00")), row(2, "b", new java.math.BigDecimal("9.99"))));
            t.add(onlyTarget(3, "c", new java.math.BigDecimal("3")));
            t.commit();
            summary = script.summary();
        }
        assertEquals(1, summary.deletes());
        assertEquals(1, summary.updates());
        assertEquals(1, summary.inserts());

        assertEquals(List.of(
                "ALTER SESSION SET REPLICATION = NONE;",
                "DELETE FROM \"APP\".\"T\" WHERE \"ID\" = 3;",
                "UPDATE \"APP\".\"T\" SET \"AMOUNT\" = 2.00 WHERE \"ID\" = 2;",
                "INSERT INTO \"APP\".\"T\" (\"ID\", \"NAME\", \"AMOUNT\") VALUES (1, 'a''b', 1.50);",
                "COMMIT;",
                "ALTER SESSION SET REPLICATION = DEFAULT;"), statements(file));
    }

    @Test
    void tableWithoutPrimaryKeyDeletesOneCopyAndMatchesNulls() throws Exception {
        Path file = dir.resolve("fix.sql");
        List<Catalog.ColumnInfo> cols = List.of(col("A", "INTEGER"), col("B", "VARCHAR"));
        try (FixScript script = new FixScript(file, "src", "tgt")) {
            FixScript.TableScript t = script.table(new TableRef("APP", "N"), cols, 2, false, List.of(), List.of());
            t.add(onlyTarget(5, null));
            t.add(onlyTarget(6, "x"));
            t.commit();
        }
        List<String> sql = statements(file);
        assertTrue(sql.contains("DELETE FROM \"APP\".\"N\" WHERE \"A\" = 5 AND \"B\" IS NULL AND ROWNUM <= 1;"), sql.toString());
        assertTrue(sql.contains("DELETE FROM \"APP\".\"N\" WHERE \"A\" = 6 AND \"B\" = 'x' AND ROWNUM <= 1;"), sql.toString());
    }

    @Test
    void lobTableRowsAreNotInsertedButDeletesAreStillWritten() throws Exception {
        Path file = dir.resolve("fix.sql");
        List<Catalog.ColumnInfo> cols = List.of(col("ID", "INTEGER"), col("TAG", "VARCHAR"));
        FixScript.Summary summary;
        try (FixScript script = new FixScript(file, "src", "tgt")) {
            FixScript.TableScript t = script.table(new TableRef("APP", "L"), cols, 1, true, List.of("NOTE"), List.of());
            t.add(onlySource(1, "t"));
            t.add(onlyTarget(2, "u"));
            t.commit();
            summary = script.summary();
        }
        assertEquals(1, summary.deletes());
        assertEquals(0, summary.inserts());
        assertEquals(1, summary.notGenerated());
        String text = Files.readString(file);
        assertTrue(text.contains("NOT inserted"), text);
        assertTrue(text.contains("NOTE"), text);
        assertFalse(statements(file).stream().anyMatch(s -> s.startsWith("INSERT")));
    }

    @Test
    void valueThatCannotBeWrittenIsNotedWithoutTheValue() throws Exception {
        Path file = dir.resolve("fix.sql");
        List<Catalog.ColumnInfo> cols = List.of(col("ID", "INTEGER"), col("D", "DOUBLE"));
        try (FixScript script = new FixScript(file, "src", "tgt")) {
            FixScript.TableScript t = script.table(new TableRef("APP", "F"), cols, 1, true, List.of(), List.of());
            t.add(onlySource(1, Double.NaN));
            t.add(onlySource(2, 2.5));
            t.commit();
            assertEquals(1, script.summary().notGenerated());
            assertEquals(1, script.summary().inserts());
        }
        String text = Files.readString(file);
        assertTrue(text.contains("NaN or infinite"), text);
        assertFalse(statements(file).stream().anyMatch(s -> s.contains("NaN")));
    }

    @Test
    void discardedTableLeavesNothingBehind() throws Exception {
        Path file = dir.resolve("fix.sql");
        List<Catalog.ColumnInfo> cols = List.of(col("ID", "INTEGER"));
        try (FixScript script = new FixScript(file, "src", "tgt")) {
            FixScript.TableScript t = script.table(new TableRef("APP", "X"), cols, 1, true, List.of(), List.of());
            t.add(onlyTarget(1));
            t.discard();
            assertEquals(0, script.summary().statements());
        }
        assertFalse(statements(file).stream().anyMatch(s -> s.startsWith("DELETE")));
        // the temporary parts are gone too
        try (var files = Files.list(dir)) {
            assertEquals(List.of("fix.sql"), files.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    void notCoveredTablesAreListedAndOnlyTheOwnerCanReadTheFile() throws Exception {
        Path file = dir.resolve("fix.sql");
        try (FixScript script = new FixScript(file, "src", "tgt")) {
            script.setNotCovered(List.of("APP.GONE does not exist on the target (create it first)"));
        }
        assertTrue(Files.readString(file).contains("-- Not covered: APP.GONE"));
        if (Files.getFileStore(file).supportsFileAttributeView("posix")) {
            assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(file));
        }
    }

    @Test
    void anExistingFileIsOverwrittenAndLockedDown() throws Exception {
        Path file = dir.resolve("fix.sql");
        Files.writeString(file, "old content that must go away");
        try (FixScript script = new FixScript(file, "src", "tgt")) {
            assertEquals(0, script.summary().statements());
        }
        assertFalse(Files.readString(file).contains("old content"));
    }
}

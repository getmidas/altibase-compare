package com.f9n.altibase.compare.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Two in-memory H2 databases play the two Altibase nodes. */
class DataCompareTest {

    private Connection source;
    private Connection target;

    @BeforeEach
    void setUp() throws SQLException {
        source = DriverManager.getConnection("jdbc:h2:mem:src;DB_CLOSE_DELAY=-1");
        target = DriverManager.getConnection("jdbc:h2:mem:tgt;DB_CLOSE_DELAY=-1");
        for (Connection c : List.of(source, target)) {
            exec(c, "DROP ALL OBJECTS");
            exec(c, "CREATE SCHEMA APP");
            exec(c, "CREATE SCHEMA OTHER");
        }

        // identical
        both("CREATE TABLE APP.T_SAME (ID INT PRIMARY KEY, NAME VARCHAR(20))");
        both("INSERT INTO APP.T_SAME VALUES (1,'a'),(2,'b'),(3,'c')");
        // count differs: source has 3, target 2
        both("CREATE TABLE APP.T_COUNT (ID INT PRIMARY KEY, NAME VARCHAR(20))");
        source.createStatement().execute("INSERT INTO APP.T_COUNT VALUES (1,'a'),(2,'b'),(3,'c')");
        target.createStatement().execute("INSERT INTO APP.T_COUNT VALUES (1,'a'),(3,'c')");
        // one row each, content differs: count(1) is not > 1, so no row compare
        both("CREATE TABLE APP.T_ONE (ID INT PRIMARY KEY, NAME VARCHAR(20))");
        source.createStatement().execute("INSERT INTO APP.T_ONE VALUES (1,'a')");
        target.createStatement().execute("INSERT INTO APP.T_ONE VALUES (1,'DIFFERENT')");
        // same count, one changed row, with a primary key
        both("CREATE TABLE APP.T_ROWS (ID INT PRIMARY KEY, NAME VARCHAR(20), AMOUNT DECIMAL(10,2))");
        source.createStatement().execute("INSERT INTO APP.T_ROWS VALUES (1,'a',1.50),(2,'b',2.00),(3,'c',3.00)");
        target.createStatement().execute("INSERT INTO APP.T_ROWS VALUES (1,'a',1.5),(2,'b',9.99),(3,'c',3.00)");
        // same count, no primary key, one row differs
        both("CREATE TABLE APP.T_NOPK (A INT, B VARCHAR(10))");
        source.createStatement().execute("INSERT INTO APP.T_NOPK VALUES (1,'x'),(2,'y'),(3,'z')");
        target.createStatement().execute("INSERT INTO APP.T_NOPK VALUES (1,'x'),(2,'y'),(3,'Q')");
        // on one side only
        source.createStatement().execute("CREATE TABLE APP.T_ONLY_SRC (ID INT PRIMARY KEY)");
        target.createStatement().execute("CREATE TABLE APP.T_ONLY_TGT (ID INT PRIMARY KEY)");
        // another schema, not selected
        both("CREATE TABLE OTHER.T_IGNORED (ID INT)");
        source.createStatement().execute("INSERT INTO OTHER.T_IGNORED VALUES (1)");
    }

    @AfterEach
    void tearDown() throws SQLException {
        source.close();
        target.close();
    }

    private void both(String sql) throws SQLException {
        exec(source, sql);
        exec(target, sql);
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private Report run(DataOptions o) throws Exception {
        o.schemas = List.of("APP");
        return new DataCompare(Catalog.withTableTypes("BASE TABLE"), o).run(source, target, "source", "target");
    }

    private static TableResult table(Report r, String name) {
        return r.tables.stream().filter(t -> t.table.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void comparesCountsAndFindsMissingTables() throws Exception {
        Report r = run(new DataOptions());

        assertEquals(7, r.tables.size()); // the OTHER schema is not selected
        assertEquals(TableResult.Status.MATCH, table(r, "T_SAME").status);
        assertEquals(TableResult.Status.COUNT_MISMATCH, table(r, "T_COUNT").status);
        assertEquals(3L, table(r, "T_COUNT").sourceCount);
        assertEquals(2L, table(r, "T_COUNT").targetCount);
        assertEquals(TableResult.Status.MISSING_IN_TARGET, table(r, "T_ONLY_SRC").status);
        assertEquals(TableResult.Status.MISSING_IN_SOURCE, table(r, "T_ONLY_TGT").status);
    }

    @Test
    void rowCompareRunsOnlyForTablesWithMoreThanOneRow() throws Exception {
        Report r = run(new DataOptions());

        // count(1) == 1 on both sides: no row compare, so the different content goes unseen by design
        assertNull(table(r, "T_ONE").rows);
        assertNotNull(table(r, "T_ONE").rowCompareSkipped);
        assertFalse(table(r, "T_ONE").differs());

        // equal data: row compared, no differences
        assertNotNull(table(r, "T_SAME").rows);
        assertEquals(0, table(r, "T_SAME").rows.total());

        // equal counts, a changed row: only the row compare can see it
        TableResult rows = table(r, "T_ROWS");
        assertEquals(TableResult.Status.MATCH, rows.status);
        assertEquals(1, rows.rows.changed);
        assertTrue(rows.rows.keyIsPrimaryKey);
        assertEquals(List.of("ID"), rows.rows.keyColumns);
        TableResult.RowDiffView d = rows.rows.diffs.get(0);
        assertEquals("ID=2", d.key());
        assertEquals("AMOUNT", d.changes().get(0).column());
        assertNull(d.changes().get(0).source(), "values stay out of the report by default");
        assertTrue(rows.differs());

        // different counts and rows on one side: the row compare names the missing row
        TableResult count = table(r, "T_COUNT");
        assertEquals(1, count.rows.onlyInSource);
        assertEquals("ID=2", count.rows.diffs.get(0).key());
    }

    @Test
    void tablesWithoutAPrimaryKeyAreComparedByWholeRow() throws Exception {
        Report r = run(new DataOptions());
        TableResult t = table(r, "T_NOPK");
        assertFalse(t.rows.keyIsPrimaryKey);
        assertEquals(1, t.rows.onlyInSource);
        assertEquals(1, t.rows.onlyInTarget);
        assertEquals(0, t.rows.changed);
        // no values in the report: the key is a digest
        assertTrue(t.rows.diffs.get(0).key().startsWith("row#"), t.rows.diffs.get(0).key());
    }

    @Test
    void showValuesPrintsThem() throws Exception {
        DataOptions o = new DataOptions();
        o.showValues = true;
        Report r = run(o);
        TableResult.ColumnChange c = table(r, "T_ROWS").rows.diffs.get(0).changes().get(0);
        assertEquals("2", c.source());
        assertEquals("9.99", c.target());
        assertTrue(table(r, "T_NOPK").rows.diffs.get(0).key().contains("A="));
    }

    @Test
    void noRowCompareLeavesOnlyCounts() throws Exception {
        DataOptions o = new DataOptions();
        o.rowCompare = false;
        Report r = run(o);
        assertTrue(r.tables.stream().allMatch(t -> t.rows == null));
        assertFalse(table(r, "T_ROWS").differs());
        assertTrue(table(r, "T_COUNT").differs());
    }

    @Test
    void onlyDifferingSkipsTablesWithEqualCounts() throws Exception {
        DataOptions o = new DataOptions();
        o.onlyDiffering = true;
        Report r = run(o);
        assertNull(table(r, "T_ROWS").rows);
        assertNotNull(table(r, "T_COUNT").rows);
    }

    @Test
    void minCountZeroAlsoComparesSingleRowTables() throws Exception {
        DataOptions o = new DataOptions();
        o.rowCompareMinCount = 0;
        Report r = run(o);
        assertEquals(1, table(r, "T_ONE").rows.changed);
    }

    @Test
    void limitStopsATableEarly() throws Exception {
        both("CREATE TABLE APP.T_BIG (ID INT PRIMARY KEY)");
        exec(source, "INSERT INTO APP.T_BIG SELECT X FROM SYSTEM_RANGE(1, 50)");
        DataOptions o = new DataOptions();
        o.maxDiffsPerTable = 5;
        TableResult t = table(run(o), "T_BIG");
        assertEquals(5, t.rows.onlyInSource);
        assertTrue(t.rows.truncated);
    }

    @Test
    void tableFilters() throws Exception {
        DataOptions o = new DataOptions();
        o.includeTables = List.of("T_COUNT", "APP.T_SAME");
        Report r = run(o);
        assertEquals(2, r.tables.size());
        o = new DataOptions();
        o.excludeTables = List.of("T_COUNT");
        assertEquals(6, run(o).tables.size());
    }

    @Test
    void fixScriptHoldsTheStatementsThatMakeTheTargetEqualTheSource(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Path file = dir.resolve("fix.sql");
        DataOptions o = new DataOptions();
        o.fixSql = file;
        Report r = run(o);

        assertNotNull(r.fix);
        assertEquals(file, r.fix.path());
        // T_COUNT: insert ID 2; T_ROWS: update ID 2; T_NOPK: delete (3,'Q'), insert (3,'z')
        assertEquals(1, r.fix.deletes());
        assertEquals(1, r.fix.updates());
        assertEquals(2, r.fix.inserts());
        List<String> sql = java.nio.file.Files.readAllLines(file).stream()
                .filter(l -> !l.isBlank() && !l.startsWith("--")).toList();
        assertTrue(sql.contains("INSERT INTO \"APP\".\"T_COUNT\" (\"ID\", \"NAME\") VALUES (2, 'b');"), sql.toString());
        assertTrue(sql.contains("UPDATE \"APP\".\"T_ROWS\" SET \"AMOUNT\" = 2.00 WHERE \"ID\" = 2;"), sql.toString());
        assertTrue(sql.contains("DELETE FROM \"APP\".\"T_NOPK\" WHERE \"A\" = 3 AND \"B\" = 'Q' AND ROWNUM <= 1;"), sql.toString());
        assertTrue(sql.contains("INSERT INTO \"APP\".\"T_NOPK\" (\"A\", \"B\") VALUES (3, 'z');"), sql.toString());

        // the tables that exist on one side only are named as not covered
        String text = java.nio.file.Files.readString(file);
        assertTrue(text.contains("-- Not covered: APP.T_ONLY_SRC does not exist on the target"), text);
        assertTrue(text.contains("-- Not covered: APP.T_ONLY_TGT exists only on the target"), text);

        // the report names the script but carries no values
        assertTrue(ReportWriter.text(r).contains("Fix script: " + file), ReportWriter.text(r));
    }

    @Test
    void fixScriptNeverCutsTheScanShortButTheReportListsOnlyTheLimit(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        both("CREATE TABLE APP.T_BIG (ID INT PRIMARY KEY)");
        exec(source, "INSERT INTO APP.T_BIG SELECT X FROM SYSTEM_RANGE(1, 50)");
        DataOptions o = new DataOptions();
        o.maxDiffsPerTable = 5;
        o.fixSql = dir.resolve("fix.sql");
        TableResult t = table(run(o), "T_BIG");
        assertEquals(50, t.rows.onlyInSource);
        assertEquals(5, t.rows.diffs.size());
        assertTrue(t.rows.listLimited);
        assertFalse(t.rows.truncated);
        assertEquals(50, java.nio.file.Files.readAllLines(o.fixSql).stream().filter(l -> l.startsWith("INSERT INTO \"APP\".\"T_BIG\"")).count());
    }

    @Test
    void fixScriptAlsoCoversASmallTableWhoseCountsDiffer(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        both("CREATE TABLE APP.T_TINY (ID INT PRIMARY KEY)");
        exec(source, "INSERT INTO APP.T_TINY VALUES (1)");
        DataOptions o = new DataOptions();
        assertNull(table(run(o), "T_TINY").rows); // 1 row vs 0: count(1) > 1 is not met, so no row compare
        o = new DataOptions();
        o.fixSql = dir.resolve("fix.sql");
        assertEquals(1, table(run(o), "T_TINY").rows.onlyInSource);
    }

    @Test
    void withoutReplicationMetaTablesTheReportJustLeavesReplicationOut() throws Exception {
        // H2 has no SYSTEM_ meta tables: the compare still works
        Report r = run(new DataOptions());
        assertFalse(r.replicationKnown());
        assertFalse(ReportWriter.text(r).contains("Replication:"));
        assertFalse(ReportWriter.text(r).contains("[not in a replication]"));
    }

    @Test
    void replicatedOnlyNeedsTheReplicationMetaTables() {
        DataOptions o = new DataOptions();
        o.replicatedOnly = true;
        SQLException e = org.junit.jupiter.api.Assertions.assertThrows(SQLException.class, () -> run(o));
        assertTrue(e.getMessage().contains("--replicated-only"), e.getMessage());
    }

    @Test
    void replicationIsShownInEveryFormat() throws Exception {
        Report r = run(new DataOptions());
        TableResult count = table(r, "T_COUNT");
        count.sourceReplication = List.of(new Replications.Item("R_SRC_TO_TGT", true, false));
        count.targetReplication = List.of(new Replications.Item("R_TGT_TO_SRC", false, true));
        for (TableResult t : r.tables) {
            if (t != count) {
                t.sourceReplication = List.of();
                t.targetReplication = List.of();
            }
        }
        assertTrue(r.replicationKnown());
        assertEquals(1, r.differingInReplication());
        assertEquals(4, r.differingOutsideReplication());

        String text = ReportWriter.text(r);
        assertTrue(text.contains("[replication: source=R_SRC_TO_TGT, target=R_TGT_TO_SRC (stopped) (partial)]"), text);
        assertTrue(text.contains("[not in a replication]"), text);
        assertTrue(text.contains("Replication: 1 differing table(s) are in a replication, 4 are not"), text);
        assertTrue(text.indexOf("Replication: 1 differing") < text.indexOf("Total differences: 5"), "the total stays last");

        r.options.format = DataOptions.Format.MARKDOWN;
        String md = ReportWriter.render(r);
        assertTrue(md.contains("| Replication |"), md);
        assertTrue(md.contains("source: R_SRC_TO_TGT; target: R_TGT_TO_SRC (stopped) (partial)"), md);

        r.options.format = DataOptions.Format.JSON;
        String json = ReportWriter.render(r);
        assertTrue(json.contains("\"differingInReplication\": 1"), json);
        assertTrue(json.contains("\"name\": \"R_TGT_TO_SRC\""), json);
        assertBalanced(json);
    }

    @Test
    void totalsAndReportFormats() throws Exception {
        Report r = run(new DataOptions());
        // T_COUNT, T_ROWS, T_NOPK, T_ONLY_SRC, T_ONLY_TGT
        assertEquals(5, r.totalDifferences());

        String text = ReportWriter.text(r);
        assertTrue(text.contains("Total differences: 5"), text);
        assertTrue(text.contains("APP.T_COUNT"));
        assertTrue(text.contains("missing in target"));

        r.options.format = DataOptions.Format.MARKDOWN;
        String md = ReportWriter.render(r);
        assertTrue(md.contains("**5 differences:**"), md);

        r.options.format = DataOptions.Format.JSON;
        String json = ReportWriter.render(r);
        assertTrue(Pattern.compile("\"summary\":\\s*\\{\\s*\"total\":\\s*5").matcher(json).find(), json);
        assertTrue(json.contains("\"status\": \"COUNT_MISMATCH\""), json);
        assertBalanced(json);
    }

    @Test
    void identicalDatabasesReportZero() throws Exception {
        DataOptions o = new DataOptions();
        o.excludeTables = List.of("T_COUNT", "T_ROWS", "T_NOPK", "T_ONLY_SRC", "T_ONLY_TGT", "T_ONE");
        Report r = run(o);
        assertEquals(0, r.totalDifferences());
        assertTrue(ReportWriter.text(r).contains("Total differences: 0"));
    }

    @Test
    void jsonEscapesStrings() throws Exception {
        Report r = run(new DataOptions());
        r.tables.get(0).error = "bad \"quote\"\nnewline \\ slash";
        r.options.format = DataOptions.Format.JSON;
        String json = ReportWriter.render(r);
        assertTrue(json.contains("bad \\\"quote\\\"\\nnewline \\\\ slash"), json);
        assertBalanced(json);
    }

    private static void assertBalanced(String json) {
        int braces = 0;
        int brackets = 0;
        boolean inString = false;
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            switch (c) {
                case '"' -> inString = true;
                case '{' -> braces++;
                case '}' -> braces--;
                case '[' -> brackets++;
                case ']' -> brackets--;
                default -> { }
            }
            assertTrue(braces >= 0 && brackets >= 0, "unbalanced at " + i);
        }
        assertEquals(0, braces);
        assertEquals(0, brackets);
        assertFalse(inString);
    }
}

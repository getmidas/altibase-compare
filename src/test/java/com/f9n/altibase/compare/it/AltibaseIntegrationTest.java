package com.f9n.altibase.compare.it;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.f9n.altibase.compare.Main;
import com.f9n.altibase.compare.data.Catalog;
import com.f9n.altibase.compare.data.DataCompare;
import com.f9n.altibase.compare.data.DataOptions;
import com.f9n.altibase.compare.data.Replications;
import com.f9n.altibase.compare.data.Report;
import com.f9n.altibase.compare.data.TableResult;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.DockerClientFactory;

/**
 * Compares two real Altibase servers (Testcontainers, {@code altibase/a_plus_edition}).
 * What the H2 tests cannot show is checked here: the catalog calls, primary keys, the sort
 * order of {@code ORDER BY}, NULLs, LOB columns and the whole command line.
 *
 * <p>Run with {@code ./gradlew integrationTest}. Skipped when Docker is not available.
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AltibaseIntegrationTest {

    private static final String SCHEMA = "CMP_IT"; // the underscore is a wildcard in metadata patterns
    private static final String FIX_SCHEMA = "CMP_FIX"; // the fix script is applied to the target here, so no other test reads it
    private static final String REPL_SCHEMA = "CMP_REPL";

    private AltibaseContainer sourceServer;
    private AltibaseContainer targetServer;

    @BeforeAll
    void startServers() throws Exception {
        assumeTrue(DockerClientFactory.instance().isDockerAvailable(), "Docker is not available");

        sourceServer = new AltibaseContainer();
        targetServer = new AltibaseContainer();
        // Both start at once; the slow part is each server creating its database.
        CompletableFuture<Void> a = CompletableFuture.runAsync(sourceServer::start);
        CompletableFuture<Void> b = CompletableFuture.runAsync(targetServer::start);
        CompletableFuture.allOf(a, b).join();
        sourceServer.awaitReady(Duration.ofMinutes(5));
        targetServer.awaitReady(Duration.ofMinutes(5));

        try (Connection s = sourceServer.connect(); Connection t = targetServer.connect()) {
            for (Connection c : List.of(s, t)) {
                for (String schema : List.of(SCHEMA, FIX_SCHEMA, REPL_SCHEMA)) {
                    exec(c, "CREATE USER " + schema + " IDENTIFIED BY " + schema.toLowerCase());
                }
            }
            seed(s, t);
            seedFix(s, t);
            seedReplication(s, t);
        }
    }

    @AfterAll
    void stopServers() {
        if (sourceServer != null) {
            sourceServer.stop();
        }
        if (targetServer != null) {
            targetServer.stop();
        }
    }

    // ---- test data ------------------------------------------------------

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement()) {
            st.execute(sql);
        }
    }

    private static void both(Connection s, Connection t, String sql) throws SQLException {
        exec(s, sql);
        exec(t, sql);
    }

    private static String q(String table) {
        return SCHEMA + "." + table;
    }

    private static void seed(Connection s, Connection t) throws SQLException {
        // identical on both sides
        both(s, t, "CREATE TABLE " + q("T_SAME") + " (ID INTEGER PRIMARY KEY, NAME VARCHAR(20))");
        for (int i = 1; i <= 3; i++) {
            both(s, t, "INSERT INTO " + q("T_SAME") + " VALUES (" + i + ", 'n" + i + "')");
        }

        // count differs: source 3 rows, target 2
        both(s, t, "CREATE TABLE " + q("T_COUNT") + " (ID INTEGER PRIMARY KEY, NAME VARCHAR(20))");
        for (int i = 1; i <= 3; i++) {
            exec(s, "INSERT INTO " + q("T_COUNT") + " VALUES (" + i + ", 'n" + i + "')");
            if (i != 2) {
                exec(t, "INSERT INTO " + q("T_COUNT") + " VALUES (" + i + ", 'n" + i + "')");
            }
        }

        // one row each, different content: count(1) is not > 1, so no row compare
        both(s, t, "CREATE TABLE " + q("T_ONE") + " (ID INTEGER PRIMARY KEY, NAME VARCHAR(20))");
        exec(s, "INSERT INTO " + q("T_ONE") + " VALUES (1, 'a')");
        exec(t, "INSERT INTO " + q("T_ONE") + " VALUES (1, 'DIFFERENT')");

        // same count, one changed value; 1.50 vs 1.5 must be equal
        both(s, t, "CREATE TABLE " + q("T_ROWS")
                + " (ID INTEGER PRIMARY KEY, NAME VARCHAR(20), AMOUNT NUMERIC(10,2), D DATE)");
        String d = "TO_DATE('2024-01-02','YYYY-MM-DD')";
        exec(s, "INSERT INTO " + q("T_ROWS") + " VALUES (1, 'a', 1.50, " + d + ")");
        exec(s, "INSERT INTO " + q("T_ROWS") + " VALUES (2, 'b', 2.00, " + d + ")");
        exec(s, "INSERT INTO " + q("T_ROWS") + " VALUES (3, 'c', 3.00, " + d + ")");
        exec(t, "INSERT INTO " + q("T_ROWS") + " VALUES (1, 'a', 1.5, " + d + ")");
        exec(t, "INSERT INTO " + q("T_ROWS") + " VALUES (2, 'b', 9.99, " + d + ")");
        exec(t, "INSERT INTO " + q("T_ROWS") + " VALUES (3, 'c', 3, " + d + ")");

        // no primary key, with NULLs; the last row differs
        both(s, t, "CREATE TABLE " + q("T_NOPK") + " (A INTEGER, B VARCHAR(10))");
        for (Connection c : List.of(s, t)) {
            exec(c, "INSERT INTO " + q("T_NOPK") + " VALUES (1, 'x')");
            exec(c, "INSERT INTO " + q("T_NOPK") + " VALUES (2, NULL)");
        }
        exec(s, "INSERT INTO " + q("T_NOPK") + " VALUES (3, 'z')");
        exec(t, "INSERT INTO " + q("T_NOPK") + " VALUES (3, 'Q')");

        // a CLOB column is left out of the compare; the other column differs
        both(s, t, "CREATE TABLE " + q("T_LOB") + " (ID INTEGER PRIMARY KEY, NOTE CLOB, TAG VARCHAR(10))");
        for (Connection c : List.of(s, t)) {
            exec(c, "INSERT INTO " + q("T_LOB") + " VALUES (1, 'big text', 't1')");
        }
        exec(s, "INSERT INTO " + q("T_LOB") + " VALUES (2, 'big text', 't2')");
        exec(t, "INSERT INTO " + q("T_LOB") + " VALUES (2, 'big text', 'DIFF')");

        // composite primary key
        both(s, t, "CREATE TABLE " + q("T_COMPOSITE")
                + " (K1 INTEGER, K2 VARCHAR(5), V INTEGER, PRIMARY KEY (K1, K2))");
        for (Connection c : List.of(s, t)) {
            exec(c, "INSERT INTO " + q("T_COMPOSITE") + " VALUES (1, 'a', 10)");
            exec(c, "INSERT INTO " + q("T_COMPOSITE") + " VALUES (2, 'a', 20)");
        }
        exec(s, "INSERT INTO " + q("T_COMPOSITE") + " VALUES (2, 'b', 30)");
        exec(t, "INSERT INTO " + q("T_COMPOSITE") + " VALUES (2, 'b', 31)");

        // string keys that sort differently by case, digits and punctuation: the server's
        // order must be the one the merge assumes, or the compare reports false differences
        both(s, t, "CREATE TABLE " + q("T_STRKEY") + " (K VARCHAR(10) PRIMARY KEY, V INTEGER)");
        int v = 0;
        for (String k : new String[] {"a", "B", "_x", "Z", "10", "9", "a b", "A"}) {
            both(s, t, "INSERT INTO " + q("T_STRKEY") + " VALUES ('" + k + "', " + (++v) + ")");
        }

        // names that differ in one character, where _ is a metadata wildcard: the columns of
        // A_B must not pick up those of AXB
        both(s, t, "CREATE TABLE " + q("A_B") + " (ID INTEGER PRIMARY KEY, C1 VARCHAR(5))");
        both(s, t, "CREATE TABLE " + q("AXB") + " (ID INTEGER PRIMARY KEY, X1 VARCHAR(5), X2 VARCHAR(5))");
        for (int i = 1; i <= 2; i++) {
            both(s, t, "INSERT INTO " + q("A_B") + " VALUES (" + i + ", 'c')");
            both(s, t, "INSERT INTO " + q("AXB") + " VALUES (" + i + ", 'x', 'y')");
        }

        // on one side only
        exec(s, "CREATE TABLE " + q("T_ONLY_SRC") + " (ID INTEGER PRIMARY KEY)");
        exec(t, "CREATE TABLE " + q("T_ONLY_TGT") + " (ID INTEGER PRIMARY KEY)");
    }

    private static void insertText(Connection c, String sql, Object... params) throws SQLException {
        try (java.sql.PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            ps.executeUpdate();
        }
    }

    /** Tables whose differences the fix script has to repair, covering every kind of statement and value. */
    private static void seedFix(Connection s, Connection t) throws SQLException {
        String f = FIX_SCHEMA + ".";

        // primary key: source 1..5; target misses 3 and 5, has 2 changed and an extra 7
        both(s, t, "CREATE TABLE " + f + "T_FIX_PK (ID INTEGER PRIMARY KEY, NAME VARCHAR(30), AMT NUMERIC(10,2))");
        for (int i = 1; i <= 5; i++) {
            exec(s, "INSERT INTO " + f + "T_FIX_PK VALUES (" + i + ", 'n" + i + "', " + i + ".50)");
        }
        exec(t, "INSERT INTO " + f + "T_FIX_PK VALUES (1, 'n1', 1.50)");
        exec(t, "INSERT INTO " + f + "T_FIX_PK VALUES (2, 'n2', 99.99)");
        exec(t, "INSERT INTO " + f + "T_FIX_PK VALUES (4, 'n4', 4.50)");
        exec(t, "INSERT INTO " + f + "T_FIX_PK VALUES (7, 'n7', 7.50)");

        // no primary key, with duplicates and NULLs: the target has too few copies of one row,
        // too many of another, and a row the source does not have
        both(s, t, "CREATE TABLE " + f + "T_FIX_NOPK (A INTEGER, B VARCHAR(10))");
        for (String v : new String[] {"(1,'x')", "(1,'x')", "(1,'x')", "(2,NULL)", "(5,'d')"}) {
            exec(s, "INSERT INTO " + f + "T_FIX_NOPK VALUES " + v);
        }
        for (String v : new String[] {"(1,'x')", "(3,'z')", "(5,'d')", "(5,'d')"}) {
            exec(t, "INSERT INTO " + f + "T_FIX_NOPK VALUES " + v);
        }

        // one row of every type the script writes literals for: it must arrive unchanged
        both(s, t, "CREATE TABLE " + f + "T_FIX_TYPES (ID INTEGER PRIMARY KEY, C_CHAR CHAR(5), C_VARCHAR VARCHAR(80),"
                + " C_NCHAR NCHAR(3), C_NVARCHAR NVARCHAR(10), C_SMALL SMALLINT, C_BIG BIGINT, C_NUM NUMERIC(10,2),"
                + " C_NUMBER NUMBER, C_FLOAT FLOAT, C_DOUBLE DOUBLE, C_REAL REAL, C_DATE DATE, C_BYTE BYTE(2), C_VARBYTE VARBYTE(4))");
        insertText(s, "INSERT INTO " + f + "T_FIX_TYPES VALUES (1, ?, ?, ?, ?, 32767, 9223372036854775807, 1234567.89,"
                + " 12345.678901, 3.14159, 2.5E-3, 1.25, TO_DATE('2026-12-08 22:22:14 123456','YYYY-MM-DD HH24:MI:SS SSSSSS'),"
                + " BYTE'0AFF', VARBYTE'0AFF11')",
                "ab", "it's a \"test\"\nline 2\r\nline 3; -- /* x */ ; DROP TABLE T", "\ud55c\uae00", "\u00fcn\u00ef");
        exec(s, "INSERT INTO " + f + "T_FIX_TYPES VALUES (2, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL)");
        for (Connection c : List.of(s, t)) {
            exec(c, "INSERT INTO " + f + "T_FIX_TYPES (ID, C_VARCHAR, C_DATE) VALUES (3, 'same', TO_DATE('2026-01-01','YYYY-MM-DD'))");
        }
        exec(t, "UPDATE " + f + "T_FIX_TYPES SET C_VARCHAR = 'stale', C_DATE = TO_DATE('2020-02-02','YYYY-MM-DD') WHERE ID = 3");

        // a bit type: the driver hands back an object the script cannot write as a literal, so the
        // row is reported as not generated rather than written wrongly
        both(s, t, "CREATE TABLE " + f + "T_FIX_EXOTIC (ID INTEGER PRIMARY KEY, C_BIT BIT(4), C_VBIT VARBIT(8))");
        exec(s, "INSERT INTO " + f + "T_FIX_EXOTIC VALUES (1, BIT'0101', VARBIT'01011')");
        exec(s, "INSERT INTO " + f + "T_FIX_EXOTIC VALUES (2, NULL, NULL)");

        // a LOB column the tool does not copy: the extra target row is deleted, the missing source row cannot be inserted
        both(s, t, "CREATE TABLE " + f + "T_FIX_LOB (ID INTEGER PRIMARY KEY, NOTE CLOB, TAG VARCHAR(10))");
        for (Connection c : List.of(s, t)) {
            exec(c, "INSERT INTO " + f + "T_FIX_LOB VALUES (1, 'text', 'one')");
        }
        exec(s, "INSERT INTO " + f + "T_FIX_LOB VALUES (2, 'text', 'two')");
        exec(t, "INSERT INTO " + f + "T_FIX_LOB VALUES (3, 'text', 'three')");
    }

    /**
     * Replications are defined, never started (there is no peer): enough for the meta tables to say
     * which table is in which replication. Altibase only accepts tables that have a primary key.
     */
    private static void seedReplication(Connection s, Connection t) throws SQLException {
        String r = REPL_SCHEMA + ".";
        both(s, t, "CREATE TABLE " + r + "T_REPL (ID INTEGER PRIMARY KEY)");
        both(s, t, "CREATE TABLE " + r + "T_REPL_SOURCE_ONLY (ID INTEGER PRIMARY KEY)");
        both(s, t, "CREATE TABLE " + r + "T_PLAIN (ID INTEGER PRIMARY KEY)");
        both(s, t, "CREATE TABLE " + r + "T_PLAIN_NOPK (A INTEGER)");
        for (String table : new String[] {"T_REPL", "T_REPL_SOURCE_ONLY", "T_PLAIN"}) {
            exec(s, "INSERT INTO " + r + table + " VALUES (1)");
            exec(s, "INSERT INTO " + r + table + " VALUES (2)");
            exec(t, "INSERT INTO " + r + table + " VALUES (1)");
        }
        exec(s, "INSERT INTO " + r + "T_PLAIN_NOPK VALUES (1)");
        exec(s, "INSERT INTO " + r + "T_PLAIN_NOPK VALUES (2)");
        exec(t, "INSERT INTO " + r + "T_PLAIN_NOPK VALUES (1)");

        exec(s, "CREATE REPLICATION R_SRC_TO_TGT WITH '127.0.0.1', 30000 FROM " + r + "T_REPL TO " + r + "T_REPL");
        exec(s, "ALTER REPLICATION R_SRC_TO_TGT ADD TABLE FROM " + r + "T_REPL_SOURCE_ONLY TO " + r + "T_REPL_SOURCE_ONLY");
        exec(t, "CREATE REPLICATION R_TGT_TO_SRC WITH '127.0.0.1', 30000 FROM " + r + "T_REPL TO " + r + "T_REPL");
    }

    // ---- the data compare itself ------------------------------------------

    private Report compare(DataOptions options) throws Exception {
        return compare(SCHEMA, options);
    }

    private Report compare(String schema, DataOptions options) throws Exception {
        options.schemas = List.of(schema);
        try (Connection s = sourceServer.connect(); Connection t = targetServer.connect()) {
            return new DataCompare(Catalog.altibase(), options).run(s, t, "source", "target");
        }
    }

    private static TableResult table(Report r, String name) {
        return r.tables.stream().filter(t -> t.table.name().equals(name)).findFirst()
                .orElseThrow(() -> new AssertionError("no result for " + name + " in " + r.tables.stream().map(x -> x.table.name()).toList()));
    }

    @Test
    void comparesAllTablesWithoutErrors() throws Exception {
        Report r = compare(new DataOptions());
        // every table was found, none failed (a failure would show a catalog or ordering problem)
        assertEquals(12, r.tables.size(), r.tables.stream().map(t -> t.table.name()).toList().toString());
        for (TableResult t : r.tables) {
            assertFalse(t.failed(), t.table.display() + ": " + t.error + " / " + (t.rows == null ? null : t.rows.error));
        }
        // T_COUNT, T_ROWS, T_NOPK, T_LOB, T_COMPOSITE, T_ONLY_SRC, T_ONLY_TGT
        assertEquals(7, r.totalDifferences());
    }

    @Test
    void countsAndMissingTables() throws Exception {
        Report r = compare(new DataOptions());
        assertEquals(TableResult.Status.MATCH, table(r, "T_SAME").status);
        assertEquals(TableResult.Status.COUNT_MISMATCH, table(r, "T_COUNT").status);
        assertEquals(3L, table(r, "T_COUNT").sourceCount);
        assertEquals(2L, table(r, "T_COUNT").targetCount);
        assertEquals(TableResult.Status.MISSING_IN_TARGET, table(r, "T_ONLY_SRC").status);
        assertEquals(TableResult.Status.MISSING_IN_SOURCE, table(r, "T_ONLY_TGT").status);
    }

    @Test
    void rowCompareFindsWhatCountsCannot() throws Exception {
        Report r = compare(new DataOptions());

        // count(1) == 1: no row compare, so different content goes unseen by design
        assertNull(table(r, "T_ONE").rows);
        assertFalse(table(r, "T_ONE").differs());

        // equal data, row compared
        assertNotNull(table(r, "T_SAME").rows);
        assertEquals(0, table(r, "T_SAME").rows.total());

        // the counts are equal, one value is not; 1.50 and 1.5 are the same number
        TableResult rows = table(r, "T_ROWS");
        assertEquals(TableResult.Status.MATCH, rows.status);
        assertEquals(1, rows.rows.total());
        assertEquals(1, rows.rows.changed);
        assertTrue(rows.rows.keyIsPrimaryKey);
        assertEquals("ID=2", rows.rows.diffs.get(0).key());
        assertEquals("AMOUNT", rows.rows.diffs.get(0).changes().get(0).column());

        // the row that only the source has
        TableResult count = table(r, "T_COUNT");
        assertEquals(1, count.rows.onlyInSource);
        assertEquals("ID=2", count.rows.diffs.get(0).key());
    }

    @Test
    void noPrimaryKeyIsComparedByWholeRowIncludingNulls() throws Exception {
        TableResult t = table(compare(new DataOptions()), "T_NOPK");
        assertFalse(t.rows.keyIsPrimaryKey);
        assertEquals(1, t.rows.onlyInSource);
        assertEquals(1, t.rows.onlyInTarget);
        assertEquals(0, t.rows.changed);
    }

    @Test
    void lobColumnsAreSkippedAndTheRestIsCompared() throws Exception {
        TableResult t = table(compare(new DataOptions()), "T_LOB");
        assertEquals(List.of("NOTE"), t.rows.skippedColumns);
        assertEquals(1, t.rows.changed);
        assertEquals("TAG", t.rows.diffs.get(0).changes().get(0).column());
    }

    @Test
    void compositePrimaryKey() throws Exception {
        TableResult t = table(compare(new DataOptions()), "T_COMPOSITE");
        assertEquals(List.of("K1", "K2"), t.rows.keyColumns);
        assertEquals(1, t.rows.changed);
        assertEquals("K1=2, K2=b", t.rows.diffs.get(0).key());
    }

    @Test
    void stringKeysSortTheWayTheMergeAssumes() throws Exception {
        TableResult t = table(compare(new DataOptions()), "T_STRKEY");
        assertFalse(t.failed(), String.valueOf(t.rows == null ? null : t.rows.error));
        assertEquals(0, t.rows.total());
    }

    @Test
    void metadataWildcardsDoNotMixUpTables() throws Exception {
        Report r = compare(new DataOptions());
        for (String name : new String[] {"A_B", "AXB"}) {
            TableResult t = table(r, name);
            assertFalse(t.failed(), name + ": " + (t.rows == null ? null : t.rows.error));
            assertEquals(List.of(), t.rows.sourceOnlyColumns, name);
            assertEquals(List.of(), t.rows.targetOnlyColumns, name);
            assertEquals(0, t.rows.total(), name);
        }
        assertEquals(List.of("ID", "C1"), table(r, "A_B").rows.comparedColumns);
    }

    @Test
    void valuesStayOutOfTheReportUnlessAsked() throws Exception {
        assertNull(table(compare(new DataOptions()), "T_ROWS").rows.diffs.get(0).changes().get(0).source());
        DataOptions withValues = new DataOptions();
        withValues.showValues = true;
        TableResult.ColumnChange c = table(compare(withValues), "T_ROWS").rows.diffs.get(0).changes().get(0);
        assertEquals("2", c.source());
        assertEquals("9.99", c.target());
    }

    // ---- the command line, end to end -------------------------------------

    private record Run(int exit, String out) {}

    private Run main(String... args) {
        PrintStream originalOut = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            int exit = Main.commandLine().execute(args);
            return new Run(exit, captured.toString(StandardCharsets.UTF_8));
        } finally {
            System.setOut(originalOut);
        }
    }

    private String[] servers(String subcommand, String... more) {
        List<String> a = new java.util.ArrayList<>(List.of(subcommand,
                "--source-server", sourceServer.address(), "--source-port", String.valueOf(sourceServer.getMappedPort(AltibaseContainer.PORT)),
                "--source-password", AltibaseContainer.PASSWORD,
                "--target-server", targetServer.address(), "--target-port", String.valueOf(targetServer.getMappedPort(AltibaseContainer.PORT)),
                "--target-password", AltibaseContainer.PASSWORD,
                "--connect-timeout", "60"));
        a.addAll(List.of(more));
        return a.toArray(new String[0]);
    }

    @Test
    void dataSubcommandExitsWithTwoAndWritesJson() {
        Run run = main(servers("data", "--schemas", SCHEMA, "--format", "json"));
        assertEquals(2, run.exit());
        JsonObject root = JsonParser.parseString(run.out()).getAsJsonObject();
        assertEquals("altibase-data-compare", root.get("format").getAsString());
        JsonObject summary = root.getAsJsonObject("summary");
        assertEquals(7, summary.get("total").getAsInt());
        assertEquals(0, summary.get("failedTables").getAsInt());
    }

    @Test
    void dataSubcommandWithTableFilterThatMatches() {
        Run run = main(servers("data", "--schemas", SCHEMA, "--tables", "T_SAME,T_STRKEY,A_B,AXB"));
        assertEquals(0, run.exit());
        assertTrue(run.out().contains("Total differences: 0"), run.out());
    }

    @Test
    void schemaSubcommandStillWorksAndSeesTheMissingTables() {
        Run run = main(servers("schema", "--schemas", SCHEMA, "--no-cache", "--format", "json"));
        assertEquals(2, run.exit());
        assertTrue(run.out().contains("T_ONLY_SRC"), run.out());
        assertTrue(run.out().contains("T_ONLY_TGT"), run.out());
    }

    // ---- replication ------------------------------------------------------

    @Test
    void reportsWhichTablesAreInAReplication() throws Exception {
        Report r = compare(REPL_SCHEMA, new DataOptions());
        assertTrue(r.replicationKnown());

        TableResult repl = table(r, "T_REPL");
        assertEquals(List.of("R_SRC_TO_TGT"), repl.sourceReplication.stream().map(Replications.Item::replication).toList());
        assertEquals(List.of("R_TGT_TO_SRC"), repl.targetReplication.stream().map(Replications.Item::replication).toList());
        assertFalse(repl.sourceReplication.get(0).started(), "defined but never started");
        assertTrue(repl.replicated());

        TableResult oneSide = table(r, "T_REPL_SOURCE_ONLY");
        assertEquals(1, oneSide.sourceReplication.size());
        assertTrue(oneSide.targetReplication.isEmpty());

        assertFalse(table(r, "T_PLAIN").replicated());
        assertFalse(table(r, "T_PLAIN_NOPK").replicated());

        // all four tables differ: two are in a replication, two are not
        assertEquals(4, r.totalDifferences());
        assertEquals(2, r.differingInReplication());
        assertEquals(2, r.differingOutsideReplication());
    }

    @Test
    void replicatedOnlyLeavesOutTheRest() throws Exception {
        DataOptions o = new DataOptions();
        o.replicatedOnly = true;
        Report r = compare(REPL_SCHEMA, o);
        assertEquals(List.of("T_REPL", "T_REPL_SOURCE_ONLY"), r.tables.stream().map(t -> t.table.name()).toList());
        assertEquals(0, r.differingOutsideReplication());
    }

    @Test
    void replicationShowsOnTheCommandLine() {
        Run text = main(servers("data", "--schemas", REPL_SCHEMA));
        assertEquals(2, text.exit());
        assertTrue(text.out().contains("[replication: source=R_SRC_TO_TGT (stopped), target=R_TGT_TO_SRC (stopped)]"), text.out());
        assertTrue(text.out().contains("[not in a replication]"), text.out());
        assertTrue(text.out().contains("Replication: 2 differing table(s) are in a replication, 2 are not"), text.out());
        assertTrue(text.out().trim().endsWith("Total differences: 4"), text.out());

        Run json = main(servers("data", "--schemas", REPL_SCHEMA, "--format", "json", "--replicated-only"));
        JsonObject summary = JsonParser.parseString(json.out()).getAsJsonObject().getAsJsonObject("summary");
        assertEquals(2, summary.get("total").getAsInt());
        assertEquals(2, summary.get("differingInReplication").getAsInt());
    }

    // ---- the fix script ----------------------------------------------------

    private static List<String> statementsOf(java.nio.file.Path script) throws java.io.IOException {
        return java.nio.file.Files.readAllLines(script, StandardCharsets.UTF_8).stream()
                .filter(l -> !l.isBlank() && !l.startsWith("--")).toList();
    }

    @Test
    void fixScriptMakesTheTargetEqualTheSource(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Path script = dir.resolve("fix.sql");

        Run run = main(servers("data", "--schemas", FIX_SCHEMA, "--fix-sql", script.toString(), "--format", "json"));
        assertEquals(2, run.exit(), run.out());
        JsonObject fix = JsonParser.parseString(run.out()).getAsJsonObject().getAsJsonObject("fixScript");
        assertEquals(script.toString(), fix.get("path").getAsString());
        // two rows cannot be written: T_FIX_LOB's (it has a CLOB) and T_FIX_EXOTIC's (a BIT value)
        assertEquals(2, fix.get("notGenerated").getAsInt(), run.out());
        String text = java.nio.file.Files.readString(script, StandardCharsets.UTF_8);
        assertTrue(text.contains("NOT inserted: the table has columns this tool does not copy (NOTE)"), text);
        assertTrue(text.contains("only in source: a AltibaseBitSet value (column type BIT)"), text);
        assertFalse(run.out().contains("DROP TABLE"), "no row value in the report");

        List<String> statements = statementsOf(script);
        assertTrue(statements.stream().anyMatch(s -> s.startsWith("DELETE FROM \"CMP_FIX\".\"T_FIX_NOPK\"") && s.contains("ROWNUM <= 1")), statements.toString());

        // run the script on the target, as an operator would
        try (Connection t = targetServer.connect()) {
            for (String statement : statements) {
                exec(t, statement.endsWith(";") ? statement.substring(0, statement.length() - 1) : statement);
            }
        }

        // compared again: nothing differs, except the two rows the script could not write
        Report after = compare(FIX_SCHEMA, new DataOptions());
        for (TableResult t : after.tables) {
            assertFalse(t.failed(), t.table.display() + ": " + t.error + " / " + (t.rows == null ? null : t.rows.error));
            if (t.table.name().equals("T_FIX_LOB") || t.table.name().equals("T_FIX_EXOTIC")) {
                assertEquals(1, t.rows.onlyInSource, t.table.display() + ": the row is left for a person");
                assertEquals(0, t.rows.onlyInTarget);
            } else {
                assertEquals(0, t.rows == null ? 0 : t.rows.total(), t.table.display() + " still differs");
                assertFalse(t.countsDiffer(), t.table.display());
            }
        }

        // a second run produces no repair for the tables that are now equal
        Run again = main(servers("data", "--schemas", FIX_SCHEMA, "--tables", "T_FIX_PK,T_FIX_NOPK,T_FIX_TYPES",
                "--fix-sql", dir.resolve("again.sql").toString()));
        assertEquals(0, again.exit(), again.out());
        assertEquals(List.of("ALTER SESSION SET REPLICATION = NONE;", "ALTER SESSION SET REPLICATION = DEFAULT;"),
                statementsOf(dir.resolve("again.sql")));
    }

    @Test
    void fixScriptNeedsTheRowCompare(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        Run run = main(servers("data", "--schemas", FIX_SCHEMA, "--no-row-compare", "--fix-sql", dir.resolve("x.sql").toString()));
        assertEquals(1, run.exit());
        assertFalse(java.nio.file.Files.exists(dir.resolve("x.sql")));
    }
}

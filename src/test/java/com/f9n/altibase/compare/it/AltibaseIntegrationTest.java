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
                exec(c, "CREATE USER " + SCHEMA + " IDENTIFIED BY " + SCHEMA.toLowerCase());
            }
            seed(s, t);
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

    // ---- the data compare itself ------------------------------------------

    private Report compare(DataOptions options) throws Exception {
        options.schemas = List.of(SCHEMA);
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
}

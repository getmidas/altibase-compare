package com.f9n.altibase.compare.schema;

import com.f9n.altibase.compare.schema.model.DiffItem;
import com.f9n.altibase.compare.schema.model.DiffItem.Category;
import com.f9n.altibase.compare.schema.model.DiffResult;
import com.f9n.altibase.compare.schema.model.SchemaSnapshot;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MarkdownPrinterTest {

    private static SchemaSnapshot snapshot(String server) {
        return new SchemaSnapshot(server, 20300, "mydb", Instant.parse("2026-12-01T22:33:58Z"),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
    }

    private static String render(String sourceLabel, String targetLabel, DiffItem... items) {
        DiffResult result = new DiffResult(snapshot("10.0.0.1"), snapshot("10.0.0.2"), List.of(items));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        new MarkdownPrinter(new PrintStream(bytes, true, StandardCharsets.UTF_8), sourceLabel, targetLabel).print(result);
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void identicalSchemasSayTheyAreIdentical() {
        String md = render(null, null);
        assertTrue(md.contains("**No differences.**"), md);
        assertTrue(md.contains("| Server | `10.0.0.1:20300/mydb` | `10.0.0.2:20300/mydb` |"), md);
    }

    @Test
    void labelsAreShownNextToTheAddresses() {
        String md = render("host-a", "host-b");
        assertTrue(md.contains("**host-a**<br>`10.0.0.1:20300/mydb`"), md);
        assertTrue(md.contains("**host-b**<br>`10.0.0.2:20300/mydb`"), md);
    }

    @Test
    void columnChangesAreSideBySideAsSourceAndDestination() {
        String md = render(null, null, DiffItem.different(Category.TABLE, "APP_A", "ORDERS", List.of(
                "+ NEW_COLUMN VARCHAR(100) [target only]",
                "- OLD_COLUMN INTEGER [source only]",
                "~ STATUS: type VARCHAR(20) → VARCHAR(50)",
                "~ NOTE: nullable true → false")));

        assertTrue(md.contains("| Column | Change | Source | Destination |"), md);
        assertTrue(md.contains("| `NEW_COLUMN` | added | — | `VARCHAR(100)` |"), md);
        assertTrue(md.contains("| `OLD_COLUMN` | removed | `INTEGER` | — |"), md);
        assertTrue(md.contains("| `STATUS` | type | `VARCHAR(20)` | `VARCHAR(50)` |"), md);
        assertTrue(md.contains("| `NOTE` | nullable | `true` | `false` |"), md);
    }

    @Test
    void propertyChangesOfIndexesAndSequencesAreSideBySide() {
        String md = render(null, null,
                DiffItem.different(Category.INDEX, "APP_A", "ORDERS.IDX", List.of("unique false → true", "columns (A ASC, B ASC) → (A ASC)")),
                DiffItem.different(Category.SEQUENCE, "APP_A", "SEQ1", List.of("MAX_VALUE: 999999 → 9999999")));

        assertTrue(md.contains("| Property | Source | Destination |"), md);
        assertTrue(md.contains("| unique | `false` | `true` |"), md);
        assertTrue(md.contains("| columns | `(A ASC, B ASC)` | `(A ASC)` |"), md);
        assertTrue(md.contains("| MAX_VALUE | `999999` | `9999999` |"), md);
    }

    @Test
    void objectsOnlyOnOneSideAreListedUnderTheirSide() {
        String md = render(null, null,
                DiffItem.onlyInSource(Category.TABLE, "APP_A", "T_OLD"),
                DiffItem.onlyInTarget(Category.TABLE, "APP_A", "T_NEW"),
                DiffItem.onlyInTarget(Category.INDEX, "APP_A", "T_NEW.PK", List.of("UNIQUE HASH (ID ASC)")));

        assertTrue(md.contains("**Only in source** (1)\n\n- `T_OLD`"), md);
        assertTrue(md.contains("**Only in destination** (1)\n\n- `T_NEW`"), md);
        assertTrue(md.contains("- `T_NEW.PK` — `UNIQUE HASH (ID ASC)`"), md);
    }

    @Test
    void codeDifferencesAreAFencedDiffWithSourceAndDestinationHeaders() {
        String md = render(null, null, DiffItem.differentWithSource(Category.FUNCTION, "APP_A", "FN_X",
                List.of("source code differs"), "BEGIN\nRETURN 'a';\nEND", "BEGIN\nRETURN 'b';\nEND"));

        assertTrue(md.contains("```diff"), md);
        assertTrue(md.contains("--- source:APP_A.FN_X"), md);
        assertTrue(md.contains("+++ destination:APP_A.FN_X"), md);
        assertTrue(md.contains("-RETURN 'a';"), md);
        assertTrue(md.contains("+RETURN 'b';"), md);
        assertFalse(md.contains("| Property |"), "a code difference needs no property table: " + md);
    }

    @Test
    void summaryTableCountsPerCategory() {
        String md = render(null, null,
                DiffItem.onlyInSource(Category.TABLE, "A", "T1"),
                DiffItem.onlyInTarget(Category.TABLE, "A", "T2"),
                DiffItem.different(Category.INDEX, "A", "I", List.of("unique false → true")));
        assertTrue(md.contains("**3 differences:** 1 only in source · 1 only in destination · 1 different"), md);
        assertTrue(md.contains("| Tables | 1 | 1 | 0 | 2 |"), md);
        assertTrue(md.contains("| Indexes | 0 | 0 | 1 | 1 |"), md);
    }

    @Test
    void pipesAndBackticksInValuesDoNotBreakTheTable() {
        assertEquals("`a\\|b`", MarkdownPrinter.code("a|b"));
        assertEquals("`` a`b ``", MarkdownPrinter.code("a`b"));
    }

    @Test
    void unparsableDetailsAreKeptAsText() {
        String[] row = MarkdownPrinter.row("something odd");
        assertEquals("something odd", row[1]);
    }
}

package com.f9n.altibase.compare.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

class DataOptionsTest {

    @Test
    void defaults() {
        DataOptions o = new DataOptions();
        assertTrue(o.schemas.isEmpty());
        assertTrue(o.rowCompare);
        assertEquals(1, o.rowCompareMinCount);
        assertEquals(100, o.maxDiffsPerTable);
        assertFalse(o.showValues);
        assertEquals(DataOptions.Format.TEXT, o.format);
    }

    @Test
    void formatNames() {
        assertEquals(DataOptions.Format.MARKDOWN, DataOptions.Format.parse("MD"));
        assertEquals(DataOptions.Format.MARKDOWN, DataOptions.Format.parse("markdown"));
        assertEquals(DataOptions.Format.JSON, DataOptions.Format.parse("Json"));
        assertThrows(IllegalArgumentException.class, () -> DataOptions.Format.parse("xml"));
    }

    @Test
    void tableSelection() {
        DataOptions o = new DataOptions();
        // no schema list: every schema except Altibase's own
        assertTrue(o.tableSelected(new TableRef("OTHER", "ORDERS")));
        assertFalse(o.tableSelected(new TableRef("SYSTEM_", "SYS_TABLES_")));

        o.schemas = List.of("GTPDB");
        assertTrue(o.tableSelected(new TableRef("GTPDB", "ORDERS")));
        assertFalse(o.tableSelected(new TableRef("OTHER", "ORDERS")));

        o.excludeTables = List.of("gtpdb.orders");
        assertFalse(o.tableSelected(new TableRef("GTPDB", "ORDERS")));
        o.excludeTables = List.of();
        o.includeTables = List.of("ORDERS");
        assertTrue(o.tableSelected(new TableRef("GTPDB", "ORDERS")));
        assertFalse(o.tableSelected(new TableRef("GTPDB", "TRADES")));
    }

    @Test
    void identifiersAreQuoted() {
        assertEquals("\"A\"\"B\"", Sql.quote("A\"B"));
        assertEquals("SELECT COUNT(1) FROM \"S\".\"T\"", Sql.countQuery(new TableRef("S", "T")));
        assertEquals("SELECT \"K\", \"V\" FROM \"S\".\"T\" ORDER BY \"K\"",
                Sql.rowQuery(new TableRef("S", "T"), List.of("K", "V"), 1));
    }
}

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
    void globMatching() {
        assertTrue(DataOptions.globMatches("POSITION_*_MONDAY", "POSITION_CASH_MONDAY"));
        assertTrue(DataOptions.globMatches("position_*_monday", "POSITION_EQ_MONDAY"));
        assertFalse(DataOptions.globMatches("POSITION_*_MONDAY", "POSITION_EQ_TUESDAY"));
        assertFalse(DataOptions.globMatches("POSITION_*_MONDAY", "POSITION_EQ_MONDAY_OLD"));
        assertTrue(DataOptions.globMatches("*", "ANYTHING"));
        assertTrue(DataOptions.globMatches("*_HISTORY", "ORDERS_EQ_HISTORY"));
        assertTrue(DataOptions.globMatches("A*B*C", "AXXBYYC"));
        assertTrue(DataOptions.globMatches("A*B*C", "ABC"));
        assertFalse(DataOptions.globMatches("A*B*C", "AXXBYY"));
        assertTrue(DataOptions.globMatches("ORDERS_EQ_2026030?", "ORDERS_EQ_20260303"));
        assertFalse(DataOptions.globMatches("ORDERS_EQ_2026030?", "ORDERS_EQ_2026030"));
        assertTrue(DataOptions.globMatches("T*", "T"));
        assertFalse(DataOptions.globMatches("", "T"));
        // '_' and '%' are not wildcards (unlike SQL LIKE)
        assertFalse(DataOptions.globMatches("T_A", "TXA"));
        assertFalse(DataOptions.globMatches("T%", "TABLE"));
    }

    @Test
    void wildcardTableSelection() {
        DataOptions o = new DataOptions();
        o.schemas = List.of("GTPDB");
        o.excludeTables = List.of("POSITION_*_MONDAY", "GTPDB.*_HISTORY", "OTHER.*");
        assertFalse(o.tableSelected(new TableRef("GTPDB", "POSITION_CASH_MONDAY")));
        assertFalse(o.tableSelected(new TableRef("GTPDB", "ORDERS_EQ_HISTORY")));
        assertTrue(o.tableSelected(new TableRef("GTPDB", "POSITION_CASH_FRIDAY")));
        assertTrue(o.tableSelected(new TableRef("GTPDB", "POSITION_EQ")));

        o.excludeTables = List.of("OTHER.*");
        assertTrue(o.tableSelected(new TableRef("GTPDB", "ORDERS")));

        o.excludeTables = List.of();
        o.includeTables = List.of("GTPDB.COMP_*");
        assertTrue(o.tableSelected(new TableRef("GTPDB", "COMP_CUSTOMER")));
        assertFalse(o.tableSelected(new TableRef("GTPDB", "ORDERS")));
    }

    @Test
    void identifiersAreQuoted() {
        assertEquals("\"A\"\"B\"", Sql.quote("A\"B"));
        assertEquals("SELECT COUNT(1) FROM \"S\".\"T\"", Sql.countQuery(new TableRef("S", "T")));
        assertEquals("SELECT \"K\", \"V\" FROM \"S\".\"T\" ORDER BY \"K\"",
                Sql.rowQuery(new TableRef("S", "T"), List.of("K", "V"), 1));
    }
}

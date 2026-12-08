package com.f9n.altibase.compare.data;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Reads tables, columns and primary keys through the standard JDBC metadata
 * calls, so nothing here depends on Altibase's internal catalog layout.
 */
public final class Catalog {

    public record ColumnInfo(String name, int sqlType, String typeName, int position) {

        private static final Set<Integer> NOT_COMPARABLE = Set.of(
                Types.BLOB, Types.CLOB, Types.NCLOB, Types.ARRAY, Types.STRUCT, Types.REF,
                Types.JAVA_OBJECT, Types.OTHER, Types.SQLXML, Types.DATALINK, Types.DISTINCT);
        private static final Set<String> NOT_COMPARABLE_NAMES = Set.of("GEOMETRY", "BLOB", "CLOB");

        /** LOBs and spatial values cannot be sorted and are too heavy to pull row by row. */
        public boolean comparable() {
            return !NOT_COMPARABLE.contains(sqlType)
                    && (typeName == null || !NOT_COMPARABLE_NAMES.contains(typeName.toUpperCase()));
        }
    }

    private final String[] tableTypes;

    private Catalog(String[] tableTypes) {
        this.tableTypes = tableTypes;
    }

    public static Catalog altibase() {
        return new Catalog(new String[] {"TABLE"});
    }

    /** For tests and other databases that name plain tables differently. */
    public static Catalog withTableTypes(String... types) {
        return new Catalog(types);
    }

    /**
     * The tables of the given schemas (all schemas when the list is empty), sorted. A schema
     * name is a pattern in the metadata call (_ and % are wildcards), so the result is
     * filtered by exact name; the caller applies its own schema and table filters on top.
     */
    public List<TableRef> listTables(Connection c, List<String> schemas) throws SQLException {
        DatabaseMetaData md = c.getMetaData();
        Set<TableRef> out = new TreeSet<>();
        List<String> patterns = new ArrayList<>(schemas);
        if (patterns.isEmpty()) {
            patterns.add(null);
        }
        for (String wanted : patterns) {
            try (ResultSet rs = md.getTables(null, wanted, "%", tableTypes)) {
                while (rs.next()) {
                    String schema = rs.getString("TABLE_SCHEM");
                    String name = rs.getString("TABLE_NAME");
                    if (schema != null && name != null && (wanted == null || wanted.equalsIgnoreCase(schema))) {
                        out.add(new TableRef(schema, name));
                    }
                }
            }
        }
        return new ArrayList<>(out);
    }

    /** Columns in table order. The metadata name patterns treat _ and % as wildcards, so results are filtered by exact name. */
    public List<ColumnInfo> columns(Connection c, TableRef table) throws SQLException {
        List<ColumnInfo> out = new ArrayList<>();
        try (ResultSet rs = c.getMetaData().getColumns(null, table.schema(), table.name(), "%")) {
            while (rs.next()) {
                if (!table.schema().equals(rs.getString("TABLE_SCHEM")) || !table.name().equals(rs.getString("TABLE_NAME"))) {
                    continue;
                }
                out.add(new ColumnInfo(
                        rs.getString("COLUMN_NAME"), rs.getInt("DATA_TYPE"),
                        rs.getString("TYPE_NAME"), rs.getInt("ORDINAL_POSITION")));
            }
        }
        out.sort(Comparator.comparingInt(ColumnInfo::position));
        return out;
    }

    /** Primary key column names in key order; empty when the table has none. */
    public List<String> primaryKey(Connection c, TableRef table) throws SQLException {
        List<Object[]> parts = new ArrayList<>();
        try (ResultSet rs = c.getMetaData().getPrimaryKeys(null, table.schema(), table.name())) {
            while (rs.next()) {
                if (!table.schema().equals(rs.getString("TABLE_SCHEM")) || !table.name().equals(rs.getString("TABLE_NAME"))) {
                    continue;
                }
                parts.add(new Object[] {rs.getInt("KEY_SEQ"), rs.getString("COLUMN_NAME")});
            }
        }
        parts.sort(Comparator.comparingInt(p -> (Integer) p[0]));
        List<String> out = new ArrayList<>();
        for (Object[] p : parts) {
            out.add((String) p[1]);
        }
        return out;
    }

    /** Schemas (upper-cased, sorted) that appear in a table list; used in messages. */
    static Set<String> schemasOf(List<TableRef> tables) {
        Set<String> out = new TreeSet<>();
        for (TableRef t : tables) {
            out.add(t.schema());
        }
        return out;
    }
}

package com.f9n.altibase.compare.data;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Which tables of one server are in an Altibase replication, read from the replication
 * meta tables ({@code SYSTEM_.SYS_REPL_ITEMS_} and {@code SYSTEM_.SYS_REPLICATIONS_}).
 *
 * <p>Altibase only replicates tables that have a primary key, so a difference in a table without
 * one, or in a table that is in no replication, is not a replication problem. That is what
 * the report uses this for.
 */
public final class Replications {

    /** One replication a table belongs to. */
    public record Item(String replication, boolean started, boolean partial) {

        /** {@code NAME}, plus {@code (stopped)} and {@code (partial)} when they apply. */
        public String describe() {
            StringBuilder sb = new StringBuilder(replication);
            if (!started) {
                sb.append(" (stopped)");
            }
            if (partial) {
                sb.append(" (partial)");
            }
            return sb.toString();
        }
    }

    private static final String QUERY =
            "SELECT i.replication_name, i.local_user_name, i.local_table_name, i.local_partition_name,"
                    + " i.condition, r.is_started"
                    + " FROM system_.sys_repl_items_ i, system_.sys_replications_ r"
                    + " WHERE i.replication_name = r.replication_name";

    private final Map<TableRef, List<Item>> byTable;

    Replications(Map<TableRef, List<Item>> byTable) {
        this.byTable = byTable;
    }

    /** Reads the replication definitions of the server; only a SELECT is issued. */
    public static Replications read(Connection c) throws SQLException {
        Map<TableRef, List<Item>> out = new HashMap<>();
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(QUERY)) {
            while (rs.next()) {
                TableRef table = new TableRef(rs.getString(2), rs.getString(3));
                // A partition or a row condition means only part of the table is replicated.
                boolean partial = rs.getString(4) != null || rs.getString(5) != null;
                out.computeIfAbsent(table, k -> new ArrayList<>())
                        .add(new Item(rs.getString(1), rs.getInt(6) != 0, partial));
            }
        }
        return new Replications(out);
    }

    /** The replications this table is in; empty when it is in none. */
    public List<Item> of(TableRef table) {
        return byTable.getOrDefault(table, List.of());
    }

    public boolean contains(TableRef table) {
        return byTable.containsKey(table);
    }

    public int tableCount() {
        return byTable.size();
    }

    /** {@code R1, R2 (stopped)}, or {@code none}. */
    public static String describe(List<Item> items) {
        return items.isEmpty() ? "none" : items.stream().map(Item::describe).collect(Collectors.joining(", "));
    }
}

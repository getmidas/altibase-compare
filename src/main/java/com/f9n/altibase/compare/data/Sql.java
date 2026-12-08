package com.f9n.altibase.compare.data;

import java.util.List;
import java.util.stream.Collectors;

/** The few SQL fragments the tool builds. Identifiers are always quoted; no value is ever spliced in. */
final class Sql {

    private Sql() {}

    static String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    static String quoteAll(List<String> identifiers) {
        return identifiers.stream().map(Sql::quote).collect(Collectors.joining(", "));
    }

    static String countQuery(TableRef table) {
        return "SELECT COUNT(1) FROM " + table.quoted();
    }

    /** Selects the columns in the given order, sorted by the first {@code keyColumns} of them. */
    static String rowQuery(TableRef table, List<String> columns, int keyColumns) {
        return "SELECT " + quoteAll(columns)
                + " FROM " + table.quoted()
                + " ORDER BY " + quoteAll(columns.subList(0, keyColumns));
    }
}

package com.f9n.altibase.compare.data;

import java.util.Comparator;

/** A table, identified by schema (Altibase user) and name, exactly as the database spells them. */
public record TableRef(String schema, String name) implements Comparable<TableRef> {

    private static final Comparator<TableRef> ORDER =
            Comparator.comparing(TableRef::schema).thenComparing(TableRef::name);

    /** Quoted for use in SQL; the names come from the catalog, never from free text. */
    public String quoted() {
        return Sql.quote(schema) + "." + Sql.quote(name);
    }

    public String display() {
        return schema + "." + name;
    }

    @Override
    public int compareTo(TableRef other) {
        return ORDER.compare(this, other);
    }
}

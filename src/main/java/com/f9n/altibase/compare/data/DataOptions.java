package com.f9n.altibase.compare.data;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** What to compare and how to report it. */
public final class DataOptions {

    public enum Format {
        TEXT,
        MARKDOWN,
        JSON;

        public static Format parse(String s) {
            return switch (s.toLowerCase(Locale.ROOT)) {
                case "text" -> TEXT;
                case "markdown", "md" -> MARKDOWN;
                case "json" -> JSON;
                default -> throw new IllegalArgumentException("unknown --format '" + s + "' (use text, markdown or json)");
            };
        }
    }

    /** Empty means every schema except Altibase's own SYSTEM_. */
    public List<String> schemas = new ArrayList<>();
    /** SCHEMA.TABLE (or TABLE) entries; empty means every table of the schemas. */
    public List<String> includeTables = new ArrayList<>();
    public List<String> excludeTables = new ArrayList<>();
    public Format format = Format.TEXT;

    /** false: only the count(1) comparison. */
    public boolean rowCompare = true;
    /** Row compare runs for tables where either side has more than this many rows. */
    public long rowCompareMinCount = 1;
    /** Row compare only the tables whose counts differ. */
    public boolean onlyDiffering;
    /** Stop a table's row compare after this many differences (0 = never stop). */
    public int maxDiffsPerTable = 100;
    public int fetchSize = 5000;
    /** Print column values in the report; by default only keys and column names, since rows may hold customer data. */
    public boolean showValues;
    /** Compare only tables that are in a replication (on either side). */
    public boolean replicatedOnly;
    /**
     * Where to write the SQL that makes the target equal the source; null for none. The script holds
     * row values, and the scan of a table then always runs to the end.
     */
    public java.nio.file.Path fixSql;

    boolean schemaSelected(String schema) {
        if (schema.equalsIgnoreCase("SYSTEM_")) {
            return false; // Altibase's own meta tables
        }
        return schemas.isEmpty() || schemas.stream().anyMatch(s -> s.equalsIgnoreCase(schema));
    }

    boolean tableSelected(TableRef t) {
        if (!schemaSelected(t.schema())) {
            return false;
        }
        if (matchesAny(excludeTables, t)) {
            return false;
        }
        return includeTables.isEmpty() || matchesAny(includeTables, t);
    }

    private static boolean matchesAny(List<String> patterns, TableRef t) {
        for (String p : patterns) {
            int dot = p.indexOf('.');
            if (dot < 0) {
                if (globMatches(p, t.name())) {
                    return true;
                }
            } else if (globMatches(p.substring(0, dot), t.schema())
                    && globMatches(p.substring(dot + 1), t.name())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Case-insensitive glob: {@code *} matches any run of characters (also none), {@code ?} exactly one.
     * Everything else is literal, including {@code _} and {@code %} (unlike SQL LIKE).
     */
    static boolean globMatches(String pattern, String text) {
        String p = pattern.toUpperCase(Locale.ROOT);
        String s = text.toUpperCase(Locale.ROOT);
        int pi = 0;
        int si = 0;
        int star = -1; // position of the last '*' in the pattern
        int resume = 0; // where in the text that '*' currently stops matching
        while (si < s.length()) {
            if (pi < p.length() && (p.charAt(pi) == '?' || p.charAt(pi) == s.charAt(si))) {
                pi++;
                si++;
            } else if (pi < p.length() && p.charAt(pi) == '*') {
                star = pi++;
                resume = si;
            } else if (star >= 0) {
                pi = star + 1;
                si = ++resume;
            } else {
                return false;
            }
        }
        while (pi < p.length() && p.charAt(pi) == '*') {
            pi++;
        }
        return pi == p.length();
    }

    String schemaDescription() {
        return schemas.isEmpty() ? "all non-system schemas" : String.join(", ", schemas);
    }
}

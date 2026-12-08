package com.f9n.altibase.compare.schema;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the one-line descriptions of a difference ("~ STATUS: type A → B",
 * "unique false → true", ...) into a property with its source and destination
 * value, for the Markdown and JSON reports.
 */
final class DetailParser {

    /** A parsed change; a missing side is {@code null} (a column that exists on one server only). */
    record Change(String column, String property, String source, String destination) {}

    // "+ COL TYPE [target only]" / "- COL TYPE [source only]"
    private static final Pattern COLUMN_ADDED = Pattern.compile("^\\+ (\\S+) (.+) \\[target only]$");
    private static final Pattern COLUMN_REMOVED = Pattern.compile("^- (\\S+) (.+) \\[source only]$");
    // "~ COL: attribute OLD → NEW"
    private static final Pattern COLUMN_CHANGED = Pattern.compile("^~ (\\S+): (\\S+) (.+?) → (.+)$");
    // "attribute OLD → NEW" (indexes, constraints, triggers, sequences)
    private static final Pattern PROPERTY_CHANGED = Pattern.compile("^(\\S+?):? (.+?) → (.+)$");

    private DetailParser() {}

    /** Empty when the line has none of the known shapes. */
    static Optional<Change> parse(String detail) {
        Matcher m = COLUMN_ADDED.matcher(detail);
        if (m.matches()) return Optional.of(new Change(m.group(1), "added", null, m.group(2)));
        m = COLUMN_REMOVED.matcher(detail);
        if (m.matches()) return Optional.of(new Change(m.group(1), "removed", m.group(2), null));
        m = COLUMN_CHANGED.matcher(detail);
        if (m.matches()) return Optional.of(new Change(m.group(1), m.group(2), m.group(3), m.group(4)));
        m = PROPERTY_CHANGED.matcher(detail);
        if (m.matches()) return Optional.of(new Change(null, m.group(1), m.group(2), m.group(3)));
        return Optional.empty();
    }
}

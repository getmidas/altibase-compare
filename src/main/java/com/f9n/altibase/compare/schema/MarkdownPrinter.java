package com.f9n.altibase.compare.schema;

import com.f9n.altibase.compare.schema.model.DiffItem;
import com.f9n.altibase.compare.schema.model.DiffResult;
import com.github.difflib.DiffUtils;
import com.github.difflib.UnifiedDiffUtils;
import com.github.difflib.patch.Patch;

import java.io.PrintStream;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Prints a diff as Markdown: every difference shown side by side as
 * Source / Destination, code differences as fenced diff blocks.
 * "Source" is the first server given, "Destination" the second.
 */
public class MarkdownPrinter {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC);
    private static final String NONE = "—";

    private final PrintStream out;
    private final String sourceLabel;
    private final String targetLabel;

    public MarkdownPrinter(PrintStream out) {
        this(out, null, null);
    }

    /** The labels, when given (e.g. host names), are shown next to the servers' addresses. */
    public MarkdownPrinter(PrintStream out, String sourceLabel, String targetLabel) {
        this.out = out;
        this.sourceLabel = sourceLabel;
        this.targetLabel = targetLabel;
    }

    public void print(DiffResult result) {
        out.println("# Altibase Schema Diff");
        out.println();
        out.println("| | Source | Destination |");
        out.println("|---|---|---|");
        out.println("| Server | " + server(sourceLabel, result.source().label()) + " | " + server(targetLabel, result.target().label()) + " |");
        out.println("| Extracted | " + TIME.format(result.source().extractedAt()) + " | " + TIME.format(result.target().extractedAt()) + " |");
        out.println();

        if (!result.hasDifferences()) {
            out.println("**No differences.** The schemas are identical.");
            out.println();
            return;
        }

        printSummary(result);

        Map<DiffItem.Category, List<DiffItem>> byCategory = result.items().stream()
                .collect(Collectors.groupingBy(DiffItem::category, LinkedHashMap::new, Collectors.toList()));
        for (var entry : byCategory.entrySet()) {
            printCategory(entry.getKey(), entry.getValue());
        }
    }

    private void printSummary(DiffResult result) {
        out.println("**" + result.items().size() + " differences:** "
                + result.countByType(DiffItem.Type.ONLY_IN_SOURCE) + " only in source · "
                + result.countByType(DiffItem.Type.ONLY_IN_TARGET) + " only in destination · "
                + result.countByType(DiffItem.Type.DIFFERENT) + " different");
        out.println();
        out.println("| Category | Only in source | Only in destination | Different | Total |");
        out.println("|---|---:|---:|---:|---:|");
        for (DiffItem.Category cat : DiffItem.Category.values()) {
            long total = result.countByCategory(cat);
            if (total == 0) continue;
            long src = count(result, cat, DiffItem.Type.ONLY_IN_SOURCE);
            long tgt = count(result, cat, DiffItem.Type.ONLY_IN_TARGET);
            long diff = count(result, cat, DiffItem.Type.DIFFERENT);
            out.println("| " + label(cat) + " | " + src + " | " + tgt + " | " + diff + " | " + total + " |");
        }
        out.println();
    }

    private static long count(DiffResult r, DiffItem.Category c, DiffItem.Type t) {
        return r.items().stream().filter(i -> i.category() == c && i.type() == t).count();
    }

    private void printCategory(DiffItem.Category category, List<DiffItem> items) {
        out.println("## " + label(category));
        out.println();
        Map<String, List<DiffItem>> bySchema = items.stream()
                .collect(Collectors.groupingBy(DiffItem::schema, LinkedHashMap::new, Collectors.toList()));

        for (var entry : bySchema.entrySet()) {
            if (category != DiffItem.Category.SCHEMA) {
                out.println("### Schema " + code(entry.getKey()));
                out.println();
            }
            printOnly(entry.getValue(), DiffItem.Type.ONLY_IN_SOURCE, "Only in source");
            printOnly(entry.getValue(), DiffItem.Type.ONLY_IN_TARGET, "Only in destination");
            for (DiffItem item : entry.getValue()) {
                if (item.type() == DiffItem.Type.DIFFERENT) {
                    printDifferent(category, item);
                }
            }
        }
    }

    private void printOnly(List<DiffItem> items, DiffItem.Type type, String title) {
        List<DiffItem> only = items.stream().filter(i -> i.type() == type).toList();
        if (only.isEmpty()) return;
        out.println("**" + title + "** (" + only.size() + ")");
        out.println();
        for (DiffItem item : only) {
            String detail = item.details().isEmpty() ? "" : " — " + code(String.join("; ", item.details()));
            out.println("- " + code(item.objectName()) + detail);
        }
        out.println();
    }

    private void printDifferent(DiffItem.Category category, DiffItem item) {
        out.println("**Different:** " + code(item.objectName()));
        out.println();

        List<String[]> rows = new ArrayList<>();
        boolean columnTable = category == DiffItem.Category.TABLE;
        for (String detail : item.details()) {
            if (item.hasSourceDiff()) continue; // "source code differs": the diff below says it
            rows.add(row(detail));
        }

        if (!rows.isEmpty()) {
            if (columnTable) {
                out.println("| Column | Change | Source | Destination |");
                out.println("|---|---|---|---|");
                for (String[] r : rows) {
                    out.println("| " + code(r[0]) + " | " + r[1] + " | " + cell(r[2]) + " | " + cell(r[3]) + " |");
                }
            } else {
                out.println("| Property | Source | Destination |");
                out.println("|---|---|---|");
                for (String[] r : rows) {
                    out.println("| " + r[1] + " | " + cell(r[2]) + " | " + cell(r[3]) + " |");
                }
            }
            out.println();
        }

        if (item.hasSourceDiff()) {
            printCodeDiff(item);
        }
    }

    /** Returns {column, change, source, destination}; a missing side is the "none" dash. */
    static String[] row(String detail) {
        return DetailParser.parse(detail)
                .map(c -> new String[]{c.column() == null ? "" : c.column(), c.property(),
                        c.source() == null ? NONE : c.source(), c.destination() == null ? NONE : c.destination()})
                .orElse(new String[]{"", detail, "", ""});
    }

    private void printCodeDiff(DiffItem item) {
        List<String> source = lines(item.sourceText());
        List<String> target = lines(item.targetText());
        Patch<String> patch = DiffUtils.diff(source, target);
        if (patch.getDeltas().isEmpty()) {
            out.println("_Only whitespace or comments differ._");
            out.println();
            return;
        }
        String name = item.schema() + "." + item.objectName();
        List<String> unified = UnifiedDiffUtils.generateUnifiedDiff("source:" + name, "destination:" + name, source, patch, 3);
        out.println("```diff");
        for (String line : unified) {
            out.println(line);
        }
        out.println("```");
        out.println();
    }

    private static List<String> lines(String text) {
        if (text == null || text.isEmpty()) return List.of();
        return List.of(text.split("\n", -1));
    }

    private static String server(String name, String address) {
        return name == null || name.isBlank() ? code(address) : "**" + name + "**<br>" + code(address);
    }

    private static String label(DiffItem.Category cat) {
        return switch (cat) {
            case SCHEMA -> "Schemas";
            case TABLE -> "Tables";
            case COLUMN -> "Columns";
            case INDEX -> "Indexes";
            case CONSTRAINT -> "Constraints";
            case TRIGGER -> "Triggers";
            case PROCEDURE -> "Stored Procedures";
            case FUNCTION -> "Functions";
            case SEQUENCE -> "Sequences";
            case VIEW -> "Views";
        };
    }

    /** A table cell: code span, with an empty value or the "none" dash left plain. */
    private static String cell(String value) {
        if (value == null || value.isEmpty() || NONE.equals(value)) return NONE;
        return code(value);
    }

    /** Inline code that survives backticks and table pipes in the value. */
    static String code(String s) {
        String escaped = s.replace("|", "\\|");
        return escaped.contains("`") ? "`` " + escaped + " ``" : "`" + escaped + "`";
    }
}

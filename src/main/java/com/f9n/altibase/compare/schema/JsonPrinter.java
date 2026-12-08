package com.f9n.altibase.compare.schema;

import com.f9n.altibase.compare.schema.model.DiffItem;
import com.f9n.altibase.compare.schema.model.DiffResult;
import com.f9n.altibase.compare.schema.model.SchemaSnapshot;
import com.github.difflib.DiffUtils;
import com.github.difflib.UnifiedDiffUtils;
import com.github.difflib.patch.Patch;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.io.PrintStream;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Prints a diff as JSON for tools and scripts. The shape is stable; "source" is
 * the first server given and "destination" the second.
 *
 * <pre>
 * { "format": "altibase-schema-diff", "version": 1,
 *   "source": {...}, "destination": {...}, "identical": false,
 *   "summary": { "total", "onlyInSource", "onlyInDestination", "different", "byCategory": {...} },
 *   "differences": [ { "category", "schema", "object", "type", "details": [...],
 *                      "changes": [ { "column", "property", "source", "destination" } ],
 *                      "code": { "source", "destination", "diff" } } ] }
 * </pre>
 */
public class JsonPrinter {

    static final int VERSION = 1;

    private final PrintStream out;
    private final String sourceLabel;
    private final String targetLabel;
    private final Gson gson = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().serializeNulls().create();

    public JsonPrinter(PrintStream out, String sourceLabel, String targetLabel) {
        this.out = out;
        this.sourceLabel = sourceLabel;
        this.targetLabel = targetLabel;
    }

    public void print(DiffResult result) {
        out.println(gson.toJson(toJson(result)));
    }

    JsonObject toJson(DiffResult result) {
        JsonObject root = new JsonObject();
        root.addProperty("format", "altibase-schema-diff");
        root.addProperty("version", VERSION);
        root.add("source", server(result.source(), sourceLabel));
        root.add("destination", server(result.target(), targetLabel));
        root.addProperty("identical", !result.hasDifferences());
        root.add("summary", summary(result));

        JsonArray differences = new JsonArray();
        for (DiffItem item : result.items()) {
            differences.add(difference(item));
        }
        root.add("differences", differences);
        return root;
    }

    private static JsonObject server(SchemaSnapshot s, String label) {
        JsonObject o = new JsonObject();
        o.addProperty("label", label == null || label.isBlank() ? null : label);
        o.addProperty("server", s.server());
        o.addProperty("port", s.port());
        o.addProperty("database", s.database());
        o.addProperty("extractedAt", s.extractedAt().toString());
        return o;
    }

    private static JsonObject summary(DiffResult result) {
        JsonObject o = new JsonObject();
        o.addProperty("total", result.items().size());
        o.addProperty("onlyInSource", result.countByType(DiffItem.Type.ONLY_IN_SOURCE));
        o.addProperty("onlyInDestination", result.countByType(DiffItem.Type.ONLY_IN_TARGET));
        o.addProperty("different", result.countByType(DiffItem.Type.DIFFERENT));

        JsonObject byCategory = new JsonObject();
        for (DiffItem.Category cat : DiffItem.Category.values()) {
            long total = result.countByCategory(cat);
            if (total == 0) continue;
            JsonObject c = new JsonObject();
            c.addProperty("total", total);
            c.addProperty("onlyInSource", count(result, cat, DiffItem.Type.ONLY_IN_SOURCE));
            c.addProperty("onlyInDestination", count(result, cat, DiffItem.Type.ONLY_IN_TARGET));
            c.addProperty("different", count(result, cat, DiffItem.Type.DIFFERENT));
            byCategory.add(name(cat), c);
        }
        o.add("byCategory", byCategory);
        return o;
    }

    private static long count(DiffResult r, DiffItem.Category c, DiffItem.Type t) {
        return r.items().stream().filter(i -> i.category() == c && i.type() == t).count();
    }

    private JsonObject difference(DiffItem item) {
        JsonObject o = new JsonObject();
        o.addProperty("category", name(item.category()));
        o.addProperty("schema", item.schema());
        o.addProperty("object", item.objectName());
        o.addProperty("type", switch (item.type()) {
            case ONLY_IN_SOURCE -> "only_in_source";
            case ONLY_IN_TARGET -> "only_in_destination";
            case DIFFERENT -> "different";
        });

        JsonArray details = new JsonArray();
        JsonArray changes = new JsonArray();
        for (String detail : item.details()) {
            details.add(detail);
            if (item.hasSourceDiff()) continue; // "source code differs": the code block says it
            Optional<DetailParser.Change> change = DetailParser.parse(detail);
            change.ifPresent(c -> changes.add(change(c)));
        }
        o.add("details", details);
        o.add("changes", changes);

        if (item.hasSourceDiff()) {
            JsonObject code = new JsonObject();
            code.addProperty("source", item.sourceText());
            code.addProperty("destination", item.targetText());
            code.addProperty("diff", unifiedDiff(item));
            o.add("code", code);
        }
        return o;
    }

    private static JsonObject change(DetailParser.Change c) {
        JsonObject o = new JsonObject();
        o.addProperty("column", c.column());
        o.addProperty("property", c.property());
        o.addProperty("source", c.source());
        o.addProperty("destination", c.destination());
        return o;
    }

    private static String unifiedDiff(DiffItem item) {
        List<String> source = lines(item.sourceText());
        List<String> target = lines(item.targetText());
        Patch<String> patch = DiffUtils.diff(source, target);
        if (patch.getDeltas().isEmpty()) return "";
        String name = item.schema() + "." + item.objectName();
        return String.join("\n", UnifiedDiffUtils.generateUnifiedDiff("source:" + name, "destination:" + name, source, patch, 3));
    }

    private static List<String> lines(String text) {
        if (text == null || text.isEmpty()) return List.of();
        return List.of(text.split("\n", -1));
    }

    private static String name(DiffItem.Category cat) {
        return cat.name().toLowerCase(Locale.ROOT);
    }
}

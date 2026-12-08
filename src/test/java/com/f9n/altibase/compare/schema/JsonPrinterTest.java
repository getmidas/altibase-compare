package com.f9n.altibase.compare.schema;

import com.f9n.altibase.compare.schema.model.DiffItem;
import com.f9n.altibase.compare.schema.model.DiffItem.Category;
import com.f9n.altibase.compare.schema.model.DiffResult;
import com.f9n.altibase.compare.schema.model.SchemaSnapshot;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class JsonPrinterTest {

    private static SchemaSnapshot snapshot(String server) {
        return new SchemaSnapshot(server, 20300, "mydb", Instant.parse("2026-12-01T22:33:58Z"),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
    }

    private static String raw(String sourceLabel, String targetLabel, DiffItem... items) {
        DiffResult result = new DiffResult(snapshot("10.0.0.1"), snapshot("10.0.0.2"), List.of(items));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        new JsonPrinter(new PrintStream(bytes, true, StandardCharsets.UTF_8), sourceLabel, targetLabel).print(result);
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private static JsonObject render(String sourceLabel, String targetLabel, DiffItem... items) {
        return JsonParser.parseString(raw(sourceLabel, targetLabel, items)).getAsJsonObject();
    }

    @Test
    void identicalSchemasProduceAnEmptyDifferenceList() {
        JsonObject json = render(null, null);
        assertEquals("altibase-schema-diff", json.get("format").getAsString());
        assertEquals(1, json.get("version").getAsInt());
        assertTrue(json.get("identical").getAsBoolean());
        assertEquals(0, json.getAsJsonArray("differences").size());
        assertEquals(0, json.getAsJsonObject("summary").get("total").getAsInt());
    }

    @Test
    void serversCarryAddressDatabaseTimeAndAnOptionalLabel() {
        JsonObject json = render("host-a", null);
        JsonObject source = json.getAsJsonObject("source");
        assertEquals("host-a", source.get("label").getAsString());
        assertEquals("10.0.0.1", source.get("server").getAsString());
        assertEquals(20300, source.get("port").getAsInt());
        assertEquals("mydb", source.get("database").getAsString());
        assertEquals("2026-12-01T22:33:58Z", source.get("extractedAt").getAsString());
        assertTrue(json.getAsJsonObject("destination").get("label").isJsonNull(), "no label is null, not an empty string");
    }

    @Test
    void summaryCountsByTypeAndCategory() {
        JsonObject summary = render(null, null,
                DiffItem.onlyInSource(Category.TABLE, "A", "T1"),
                DiffItem.onlyInTarget(Category.TABLE, "A", "T2"),
                DiffItem.different(Category.INDEX, "A", "I", List.of("unique false → true")))
                .getAsJsonObject("summary");

        assertEquals(3, summary.get("total").getAsInt());
        assertEquals(1, summary.get("onlyInSource").getAsInt());
        assertEquals(1, summary.get("onlyInDestination").getAsInt());
        assertEquals(1, summary.get("different").getAsInt());
        JsonObject tables = summary.getAsJsonObject("byCategory").getAsJsonObject("table");
        assertEquals(2, tables.get("total").getAsInt());
        assertEquals(1, tables.get("onlyInDestination").getAsInt());
        assertEquals(1, summary.getAsJsonObject("byCategory").getAsJsonObject("index").get("different").getAsInt());
        assertFalse(summary.getAsJsonObject("byCategory").has("view"), "categories without differences are left out");
    }

    @Test
    void columnChangesAreStructuredAndMissingSidesAreNull() {
        JsonArray changes = render(null, null, DiffItem.different(Category.TABLE, "APP_A", "ORDERS", List.of(
                "+ NEW_COLUMN VARCHAR(100) [target only]",
                "- OLD_COLUMN INTEGER [source only]",
                "~ STATUS: type VARCHAR(20) → VARCHAR(50)")))
                .getAsJsonArray("differences").get(0).getAsJsonObject().getAsJsonArray("changes");

        assertEquals(3, changes.size());
        JsonObject added = changes.get(0).getAsJsonObject();
        assertEquals("NEW_COLUMN", added.get("column").getAsString());
        assertEquals("added", added.get("property").getAsString());
        assertTrue(added.get("source").isJsonNull());
        assertEquals("VARCHAR(100)", added.get("destination").getAsString());
        JsonObject removed = changes.get(1).getAsJsonObject();
        assertEquals("INTEGER", removed.get("source").getAsString());
        assertTrue(removed.get("destination").isJsonNull());
        JsonObject changed = changes.get(2).getAsJsonObject();
        assertEquals("STATUS", changed.get("column").getAsString());
        assertEquals("type", changed.get("property").getAsString());
        assertEquals("VARCHAR(20)", changed.get("source").getAsString());
        assertEquals("VARCHAR(50)", changed.get("destination").getAsString());
    }

    @Test
    void differenceCarriesTypeCategoryAndTheRawDetails() {
        JsonObject d = render(null, null,
                DiffItem.onlyInTarget(Category.INDEX, "APP_A", "T.PK", List.of("UNIQUE HASH (ID ASC)")))
                .getAsJsonArray("differences").get(0).getAsJsonObject();
        assertEquals("index", d.get("category").getAsString());
        assertEquals("APP_A", d.get("schema").getAsString());
        assertEquals("T.PK", d.get("object").getAsString());
        assertEquals("only_in_destination", d.get("type").getAsString());
        assertEquals("UNIQUE HASH (ID ASC)", d.getAsJsonArray("details").get(0).getAsString());
        assertEquals(0, d.getAsJsonArray("changes").size());
        assertFalse(d.has("code"));
    }

    @Test
    void codeDifferencesCarryBothSourcesAndTheUnifiedDiff() {
        JsonObject d = render(null, null, DiffItem.differentWithSource(Category.FUNCTION, "APP_A", "FN_X",
                List.of("source code differs"), "BEGIN\nRETURN 'a' < 'b';\nEND", "BEGIN\nRETURN 'b' < 'c';\nEND"))
                .getAsJsonArray("differences").get(0).getAsJsonObject();

        JsonObject code = d.getAsJsonObject("code");
        assertEquals("BEGIN\nRETURN 'a' < 'b';\nEND", code.get("source").getAsString());
        assertEquals("BEGIN\nRETURN 'b' < 'c';\nEND", code.get("destination").getAsString());
        String diff = code.get("diff").getAsString();
        assertTrue(diff.contains("--- source:APP_A.FN_X"), diff);
        assertTrue(diff.contains("+++ destination:APP_A.FN_X"), diff);
        assertTrue(diff.contains("-RETURN 'a' < 'b';"), diff);
        assertEquals(0, d.getAsJsonArray("changes").size(), "a code difference has no property changes");
    }

    @Test
    void sourcesAreNotHtmlEscaped() {
        String json = raw(null, null, DiffItem.differentWithSource(Category.VIEW, "A", "V",
                List.of("view definition differs"), "select a<b", "select a>b"));
        assertTrue(json.contains("select a<b"), json);
        assertFalse(json.contains("\\u003c"), json);
    }

    @Test
    void unparsableDetailsAreKeptRawAndProduceNoChange() {
        JsonObject d = render(null, null, DiffItem.different(Category.TRIGGER, "A", "TRG", List.of("something odd")))
                .getAsJsonArray("differences").get(0).getAsJsonObject();
        assertEquals("something odd", d.getAsJsonArray("details").get(0).getAsString());
        assertEquals(0, d.getAsJsonArray("changes").size());
    }
}

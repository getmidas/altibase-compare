package com.f9n.altibase.compare.schema;

import com.f9n.altibase.compare.ConnectionConfig;
import com.f9n.altibase.compare.schema.SchemaCache.Part;
import com.f9n.altibase.compare.schema.model.TableInfo;
import com.f9n.altibase.compare.schema.model.ViewInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class SchemaCacheTest {

    @TempDir
    Path dir;

    private final ConnectionConfig server1 = new ConnectionConfig("10.0.0.1", 20300, "u", "p", "mydb", 10);
    private final ConnectionConfig server2 = new ConnectionConfig("10.0.0.2", 20300, "u", "p", "mydb", 10);
    private final Duration hour = Duration.ofHours(1);

    private static List<ViewInfo> views() {
        return List.of(new ViewInfo("APP_A", "V1", "select 1"), new ViewInfo("APP_A", "V2", "select 2"));
    }

    @Test
    void partsRoundTripPerSchemaAndType() {
        SchemaCache cache = new SchemaCache(dir, hour);
        cache.save(server1, "APP_A", Part.VIEWS, views());

        assertEquals(views(), cache.load(server1, "APP_A", Part.VIEWS, ViewInfo.class).orElseThrow());
        assertTrue(cache.load(server1, "APP_A", Part.TABLES, TableInfo.class).isEmpty(), "another type is a miss");
        assertTrue(cache.load(server1, "APP_B", Part.VIEWS, ViewInfo.class).isEmpty(), "another schema is a miss");
        assertTrue(cache.load(server2, "APP_A", Part.VIEWS, ViewInfo.class).isEmpty(), "another server is a miss");
    }

    @Test
    void anEmptyPartIsACacheHitNotAMiss() {
        SchemaCache cache = new SchemaCache(dir, hour);
        cache.save(server1, "APP_C", Part.VIEWS, List.of());
        assertEquals(List.of(), cache.load(server1, "APP_C", Part.VIEWS, ViewInfo.class).orElseThrow());
    }

    @Test
    void schemaListRoundTrips() {
        SchemaCache cache = new SchemaCache(dir, hour);
        assertTrue(cache.loadSchemas(server1).isEmpty());
        cache.saveSchemas(server1, List.of("APP_A", "APP_C", "APP_B"));
        assertEquals(List.of("APP_A", "APP_C", "APP_B"), cache.loadSchemas(server1).orElseThrow());
    }

    @Test
    void expiredPartsAreMisses() {
        new SchemaCache(dir, hour).save(server1, "APP_A", Part.VIEWS, views());
        SchemaCache expired = new SchemaCache(dir, Duration.ofSeconds(-1));
        assertTrue(expired.load(server1, "APP_A", Part.VIEWS, ViewInfo.class).isEmpty());
    }

    @Test
    void refreshIgnoresExistingPartsButStillWrites() {
        new SchemaCache(dir, hour).save(server1, "APP_A", Part.VIEWS, views());

        SchemaCache refresh = new SchemaCache(dir, hour, false);
        assertTrue(refresh.load(server1, "APP_A", Part.VIEWS, ViewInfo.class).isEmpty());
        refresh.save(server1, "APP_A", Part.TABLES, List.of(new TableInfo("APP_A", "T", List.of())));

        assertTrue(new SchemaCache(dir, hour).load(server1, "APP_A", Part.TABLES, TableInfo.class).isPresent());
    }

    @Test
    void aCorruptPartIsAMissNotAFailure() throws IOException {
        SchemaCache cache = new SchemaCache(dir, hour);
        cache.save(server1, "APP_A", Part.VIEWS, views());
        Path file = cache.partFile(server1, "APP_A", Part.VIEWS);
        Files.writeString(file, "{ not json");
        assertTrue(cache.load(server1, "APP_A", Part.VIEWS, ViewInfo.class).isEmpty());
    }

    @Test
    void savingLeavesNoTemporaryFiles() throws IOException {
        SchemaCache cache = new SchemaCache(dir, hour);
        cache.save(server1, "APP_A", Part.VIEWS, views());
        try (Stream<Path> files = Files.list(cache.dir(server1))) {
            assertEquals(List.of("APP_A.views.json"), files.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    void unsafeSchemaNamesStayInsideTheCacheDirectory() {
        SchemaCache cache = new SchemaCache(dir, hour);
        Path file = cache.partFile(server1, "../../evil", Part.VIEWS);
        assertTrue(file.normalize().startsWith(dir.normalize()), file.toString());
    }
}

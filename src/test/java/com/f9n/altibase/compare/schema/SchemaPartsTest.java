package com.f9n.altibase.compare.schema;

import com.f9n.altibase.compare.ConnectionConfig;
import com.f9n.altibase.compare.schema.SchemaCache.Part;
import com.f9n.altibase.compare.schema.model.IndexInfo;
import com.f9n.altibase.compare.schema.model.TableInfo;
import com.f9n.altibase.compare.schema.model.ViewInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** The caching and resume behaviour of SchemaExtractor.part. */
class SchemaPartsTest {

    @TempDir
    Path dir;

    private final ConnectionConfig config = new ConnectionConfig("10.0.0.1", 20300, "u", "p", "mydb", 10);

    private SchemaExtractor extractor(Connection connection) {
        return new SchemaExtractor(connection, config, Set.of());
    }

    private SchemaCache cache() {
        return new SchemaCache(dir, Duration.ofHours(1));
    }

    private static List<ViewInfo> views() {
        return List.of(new ViewInfo("APP_A", "V1", "select 1"));
    }

    @Test
    void aMissExtractsAndStoresAndTheNextRunReusesIt() throws SQLException {
        AtomicInteger calls = new AtomicInteger();

        List<ViewInfo> first = extractor(null).part(cache(), "APP_A", Part.VIEWS, ViewInfo.class,
                () -> { calls.incrementAndGet(); return views(); }, false);
        List<ViewInfo> second = extractor(null).part(cache(), "APP_A", Part.VIEWS, ViewInfo.class,
                () -> { calls.incrementAndGet(); return views(); }, false);

        assertEquals(views(), first);
        assertEquals(views(), second);
        assertEquals(1, calls.get(), "the second run must come from the cache");
    }

    @Test
    void aRunThatDiesHalfWayKeepsWhatItFinishedAndTheNextRunOnlyDoesTheRest() {
        AtomicInteger tableCalls = new AtomicInteger();
        AtomicInteger viewCalls = new AtomicInteger();
        SchemaCache cache = cache();

        // run 1: APP_A tables and views succeed, APP_B tables fail (connection lost)
        SchemaExtractor run1 = extractor(null);
        assertThrows(SQLException.class, () -> {
            run1.part(cache, "APP_A", Part.TABLES, TableInfo.class, () -> { tableCalls.incrementAndGet(); return List.of(); }, true);
            run1.part(cache, "APP_A", Part.VIEWS, ViewInfo.class, () -> { viewCalls.incrementAndGet(); return views(); }, false);
            run1.part(cache, "APP_B", Part.TABLES, TableInfo.class, () -> { throw new SQLException("connection lost"); }, true);
        });
        assertEquals(1, tableCalls.get());
        assertEquals(1, viewCalls.get());

        // run 2: everything APP_A is reused, APP_B is extracted now
        SchemaExtractor run2 = extractor(null);
        assertDoesNotThrow(() -> {
            run2.part(cache, "APP_A", Part.TABLES, TableInfo.class, () -> { tableCalls.incrementAndGet(); return List.of(); }, true);
            run2.part(cache, "APP_A", Part.VIEWS, ViewInfo.class, () -> { viewCalls.incrementAndGet(); return views(); }, false);
            run2.part(cache, "APP_B", Part.TABLES, TableInfo.class, () -> { tableCalls.incrementAndGet(); return List.of(); }, true);
        });
        assertEquals(2, tableCalls.get(), "only APP_B tables were extracted again");
        assertEquals(1, viewCalls.get(), "APP_A views came from the cache");
    }

    @Test
    void aRequiredPartFailurePropagates() {
        assertThrows(SQLException.class, () -> extractor(null).part(cache(), "APP_A", Part.TABLES, TableInfo.class,
                () -> { throw new SQLException("boom"); }, true));
    }

    @Test
    void anOptionalPartFailureIsSkippedAndNotCached() throws SQLException {
        SchemaCache cache = cache();
        List<ViewInfo> got = extractor(null).part(cache, "APP_A", Part.VIEWS, ViewInfo.class,
                () -> { throw new SQLException("SYS_VIEWS_ not available"); }, false);

        assertEquals(List.of(), got);
        assertTrue(cache.load(config, "APP_A", Part.VIEWS, ViewInfo.class).isEmpty(), "a failed part must be retried next time");
    }

    @Test
    void aPartExtractedWithSkippedFailuresIsReturnedButNotCached() throws SQLException {
        Connection connection = Mockito.mock(Connection.class);
        Mockito.when(connection.getMetaData()).thenThrow(new SQLException("metadata unavailable"));
        SchemaExtractor extractor = extractor(connection);
        SchemaCache cache = cache();

        // extractIndexes logs and skips the failure; the result is incomplete
        List<IndexInfo> got = extractor.part(cache, "APP_A", Part.INDEXES, IndexInfo.class,
                () -> extractor.extractIndexes(List.of(new TableInfo("APP_A", "T", List.of()))), false);

        assertEquals(List.of(), got);
        assertTrue(cache.load(config, "APP_A", Part.INDEXES, IndexInfo.class).isEmpty(),
                "an incomplete part must not be cached as if it were complete");
    }

    @Test
    void withoutACacheEverythingIsExtracted() throws SQLException {
        AtomicInteger calls = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            extractor(null).part(null, "APP_A", Part.VIEWS, ViewInfo.class, () -> { calls.incrementAndGet(); return views(); }, false);
        }
        assertEquals(2, calls.get());
    }

    @Test
    void aFullyCachedRunNeverOpensAConnection() throws SQLException {
        AtomicInteger opened = new AtomicInteger();
        SchemaCache cache = cache();
        cache.saveSchemas(config, List.of("APP_A"));
        for (Part part : Part.values()) {
            switch (part) {
                case TABLES -> cache.save(config, "APP_A", part, List.of(new TableInfo("APP_A", "T", List.of())));
                case VIEWS -> cache.save(config, "APP_A", part, views());
                default -> cache.save(config, "APP_A", part, List.of());
            }
        }

        try (SchemaExtractor extractor = new SchemaExtractor(() -> { opened.incrementAndGet(); throw new SQLException("must not connect"); },
                config, Set.of("APP_A"))) {
            var snapshot = extractor.extract(cache);
            assertEquals(List.of("APP_A"), snapshot.schemas());
            assertEquals(1, snapshot.tables().size());
            assertEquals(1, snapshot.views().size());
        }
        assertEquals(0, opened.get());
    }

    @Test
    void theSchemaFilterNarrowsTheCachedSchemaList() throws SQLException {
        SchemaCache cache = cache();
        cache.saveSchemas(config, List.of("APP_C", "APP_A", "APP_B"));
        for (String schema : List.of("APP_A", "APP_B")) {
            for (Part part : Part.values()) {
                cache.save(config, schema, part, List.of());
            }
        }
        try (SchemaExtractor extractor = new SchemaExtractor(() -> { throw new SQLException("must not connect"); },
                config, Set.of("APP_A", "APP_B"))) {
            assertEquals(List.of("APP_A", "APP_B"), extractor.extract(cache).schemas());
        }
    }

    @Test
    void theSnapshotIsAsOldAsTheOldestPartServedFromTheCache() throws Exception {
        SchemaCache cache = cache();
        cache.saveSchemas(config, List.of("APP_A"));
        for (Part part : Part.values()) {
            cache.save(config, "APP_A", part, List.of());
        }
        // age one part: rewrite its file with an old timestamp
        java.nio.file.Path file = cache.partFile(config, "APP_A", Part.VIEWS);
        String old = "2026-01-01T00:00:00Z";
        java.nio.file.Files.writeString(file, java.nio.file.Files.readString(file).replaceFirst("\"extractedAt\": \"[^\"]+\"", "\"extractedAt\": \"" + old + "\""));

        SchemaCache reader = new SchemaCache(dir, Duration.ofDays(3650));
        try (SchemaExtractor extractor = new SchemaExtractor(() -> { throw new SQLException("must not connect"); }, config, Set.of())) {
            assertEquals(java.time.Instant.parse(old), extractor.extract(reader).extractedAt());
        }
    }

    @Test
    void aSnapshotOfJustWrittenPartsIsNotOlderThanTheirWriting() throws Exception {
        java.time.Instant before = java.time.Instant.now();
        SchemaCache cache = cache();
        cache.saveSchemas(config, List.of());
        try (SchemaExtractor extractor = new SchemaExtractor(() -> { throw new SQLException("must not connect"); }, config, Set.of())) {
            assertFalse(extractor.extract(cache).extractedAt().isBefore(before));
        }
    }
}

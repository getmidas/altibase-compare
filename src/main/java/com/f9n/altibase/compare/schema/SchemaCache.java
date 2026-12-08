package com.f9n.altibase.compare.schema;

import com.f9n.altibase.compare.ConnectionConfig;
import com.google.gson.*;
import com.google.gson.reflect.TypeToken;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Caches a server's schema in small parts, one file per schema and object type
 * ({@code <server>_<port>_<db>/<SCHEMA>.tables.json}, {@code .views.json}, ...),
 * each written as soon as it has been extracted. An extraction that dies half
 * way (connection lost, timeout, Ctrl-C) therefore keeps everything it finished,
 * and the next run only extracts what is missing or expired.
 */
public class SchemaCache {

    /** The object types a schema is split into. */
    public enum Part {
        TABLES, INDEXES, CONSTRAINTS, TRIGGERS, PROCEDURES, SEQUENCES, VIEWS;

        String fileSuffix() {
            return name().toLowerCase();
        }
    }

    private static final Logger log = LoggerFactory.getLogger(SchemaCache.class);
    private static final String SCHEMAS_FILE = "_schemas.json";

    private final Path cacheDir;
    private final Duration ttl;
    private final boolean readEnabled;
    private final Gson gson;
    /** The oldest part read from the cache, per server directory: how old the data being compared is. */
    private final ConcurrentMap<Path, Instant> oldestRead = new ConcurrentHashMap<>();

    public SchemaCache(Path cacheDir, Duration ttl) {
        this(cacheDir, ttl, true);
    }

    /** With {@code readEnabled} false nothing is read back (refresh), but parts are still written. */
    public SchemaCache(Path cacheDir, Duration ttl, boolean readEnabled) {
        this.cacheDir = cacheDir;
        this.ttl = ttl;
        this.readEnabled = readEnabled;
        this.gson = new GsonBuilder()
                .setPrettyPrinting()
                .registerTypeAdapter(Instant.class, new InstantAdapter())
                .create();
    }

    /** The names of all non-system schemas of the server, whatever the schema filter. */
    public Optional<List<String>> loadSchemas(ConnectionConfig config) {
        return read(dir(config).resolve(SCHEMAS_FILE), String.class);
    }

    public void saveSchemas(ConnectionConfig config, List<String> schemas) {
        write(dir(config).resolve(SCHEMAS_FILE), schemas);
    }

    public <T> Optional<List<T>> load(ConnectionConfig config, String schema, Part part, Class<T> type) {
        return read(partFile(config, schema, part), type);
    }

    public <T> void save(ConnectionConfig config, String schema, Part part, List<T> items) {
        write(partFile(config, schema, part), items);
    }

    /** When the oldest part read from the cache for this server was extracted, if any was read. */
    public Optional<Instant> oldestRead(ConnectionConfig config) {
        return Optional.ofNullable(oldestRead.get(dir(config)));
    }

    private <T> Optional<List<T>> read(Path file, Class<T> type) {
        if (!readEnabled || !Files.exists(file)) {
            return Optional.empty();
        }
        try {
            PartFile pf = gson.fromJson(Files.readString(file), PartFile.class);
            if (pf == null || pf.extractedAt == null || pf.items == null) return Optional.empty();

            Duration age = Duration.between(pf.extractedAt, Instant.now());
            if (age.compareTo(ttl) > 0) {
                log.debug("Cache part expired (age={}s, ttl={}s): {}", age.toSeconds(), ttl.toSeconds(), file.getFileName());
                return Optional.empty();
            }
            Type listType = TypeToken.getParameterized(List.class, type).getType();
            List<T> items = gson.fromJson(pf.items, listType);
            if (items != null) {
                oldestRead.merge(file.getParent(), pf.extractedAt, (a, b) -> a.isBefore(b) ? a : b);
            }
            return Optional.ofNullable(items);
        } catch (Exception e) {
            log.warn("Failed to read cache part {}: {}", file.getFileName(), e.getMessage());
            return Optional.empty();
        }
    }

    private void write(Path file, List<?> items) {
        PartFile pf = new PartFile();
        pf.extractedAt = Instant.now();
        pf.items = gson.toJsonTree(items);
        try {
            Files.createDirectories(file.getParent());
            // Write to a temp file and move it into place, so a part is either
            // complete or absent, even if the process is killed while writing.
            Path tmp = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
            try {
                Files.writeString(tmp, gson.toJson(pf));
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException e) {
            log.warn("Failed to write cache part {}: {}", file.getFileName(), e.getMessage());
        }
    }

    Path dir(ConnectionConfig config) {
        return cacheDir.resolve(safe(config.server().replace('.', '-')) + "_" + config.port() + "_" + safe(config.database()));
    }

    Path partFile(ConnectionConfig config, String schema, Part part) {
        return dir(config).resolve(safe(schema) + "." + part.fileSuffix() + ".json");
    }

    private static String safe(String s) {
        return s.replaceAll("[^A-Za-z0-9_$.-]", "_");
    }

    private static class PartFile {
        Instant extractedAt;
        JsonElement items;
    }

    private static class InstantAdapter implements JsonSerializer<Instant>, JsonDeserializer<Instant> {
        @Override
        public JsonElement serialize(Instant src, Type typeOfSrc, JsonSerializationContext context) {
            return new JsonPrimitive(src.toString());
        }

        @Override
        public Instant deserialize(JsonElement json, Type typeOfT, JsonDeserializationContext context) throws JsonParseException {
            return Instant.parse(json.getAsString());
        }
    }
}

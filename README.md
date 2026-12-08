# altibase-compare

Compares two Altibase servers. Two subcommands:

| Command | Compares |
|---|---|
| `schema` | the structure: schemas, tables, indexes, constraints, triggers, procedures and functions, sequences, views |
| `data` | the contents: `count(1)` of every table, and a row based compare of the tables that have more than one row |

Both read only (`SELECT`), take the same connection options and environment variables, write `text`, `markdown` or `json` reports, and exit with `0` (no differences), `2` (differences found) or `1` (error).

```bash
java -jar altibase-compare.jar schema --source-server <a> --target-server <b>
java -jar altibase-compare.jar data   --source-server <a> --target-server <b>
```

`schema` compares:

- Schemas (users)
- Tables (column names, types, sizes, nullability, defaults)
- Indexes (existence, uniqueness, type, columns and sort order)
- Constraints (primary/foreign keys, unique, check; NOT NULL is covered by column comparison)
- Triggers (existence, enabled state, table + source)
- Stored Procedures and Functions (existence + source)
- Sequences (min/max values, cycle, cache size)
- Views (existence + definition)

See [DEVELOPMENT.md](DEVELOPMENT.md) for build instructions and release workflow.

## Quick Start

```bash
./gradlew shadowJar
java -jar build/libs/altibase-compare.jar schema \
  --source-server 192.168.1.1 \
  --source-user sys \
  --source-password manager \
  --target-server 192.168.1.2 \
  --target-user sys \
  --target-password manager
```

## Schema compare

### CLI arguments

```bash
java -jar build/libs/altibase-compare.jar schema \
  --source-server 192.168.1.1 \
  --source-port 20300 \
  --source-user sys \
  --source-password manager \
  --source-database mydb \
  --target-server 192.168.1.2 \
  --target-port 20300 \
  --target-user sys \
  --target-password manager \
  --target-database mydb
```

### Environment variables

All options can also be set via environment variables, which is useful for keeping passwords out of shell history:

```bash
export ALTIBASE_SOURCE_SERVER=192.168.1.1
export ALTIBASE_SOURCE_USER=sys
export ALTIBASE_SOURCE_PASSWORD=manager
export ALTIBASE_TARGET_SERVER=192.168.1.2
export ALTIBASE_TARGET_USER=sys
export ALTIBASE_TARGET_PASSWORD=manager

java -jar build/libs/altibase-compare.jar schema
```

CLI arguments take precedence over environment variables, so you can mix them:

```bash
export ALTIBASE_SOURCE_PASSWORD=secret123
export ALTIBASE_TARGET_PASSWORD=secret456

java -jar build/libs/altibase-compare.jar schema \
  --source-server 192.168.1.1 \
  --target-server 192.168.1.2
```

Full list of supported environment variables:

| Variable | Default | Description |
|----------|---------|-------------|
| `ALTIBASE_SOURCE_SERVER` | `127.0.0.1` | Source server hostname/IP |
| `ALTIBASE_SOURCE_PORT` | `20300` | Source server port |
| `ALTIBASE_SOURCE_USER` | `sys` | Source username |
| `ALTIBASE_SOURCE_PASSWORD` | `manager` | Source password |
| `ALTIBASE_SOURCE_DATABASE` | `mydb` | Source database |
| `ALTIBASE_TARGET_SERVER` | `127.0.0.1` | Target server hostname/IP |
| `ALTIBASE_TARGET_PORT` | `20300` | Target server port |
| `ALTIBASE_TARGET_USER` | `sys` | Target username |
| `ALTIBASE_TARGET_PASSWORD` | `manager` | Target password |
| `ALTIBASE_TARGET_DATABASE` | `mydb` | Target database |
| `ALTIBASE_CONNECT_TIMEOUT` | `10` | Connection timeout (seconds) |

### Filtering schemas

```bash
java -jar build/libs/altibase-compare.jar schema \
  --source-server 192.168.1.1 \
  --target-server 192.168.1.2 \
  --schemas USER1,USER2
```

### Caching

Schema extraction can be slow on large databases (minutes per server). The cache is split into small parts, one file per schema and object type, and each part is written as soon as it is extracted:

```
~/.altibase-compare/schema-cache/<server>_<port>_<db>/
  _schemas.json
  APP_A.tables.json   APP_A.indexes.json   APP_A.constraints.json   APP_A.triggers.json
  APP_A.procedures.json   APP_A.sequences.json   APP_A.views.json
  APP_B.tables.json ...
```

If a run dies half way (connection lost, timeout, Ctrl-C), everything it finished is kept; the next run only extracts what is missing or expired. A run whose parts are all cached does not connect at all. A part that was only partly extracted (a failure was logged and skipped) is not cached, so it is retried. Changing `--schemas` reuses the parts already cached for the other schemas.

```bash
# custom cache directory and TTL
java -jar build/libs/altibase-compare.jar schema \
  --source-server 192.168.1.1 \
  --target-server 192.168.1.2 \
  --cache-dir /tmp/schema-cache \
  --cache-ttl 7200

# ignore the cached parts but write fresh ones
java -jar build/libs/altibase-compare.jar schema ... --refresh-cache

# skip the cache entirely
java -jar build/libs/altibase-compare.jar schema ... --no-cache
```

Default cache directory: `~/.altibase-compare/schema-cache/`  
Default TTL: 3600 seconds (per part)

Cache files from earlier versions (`<server>_<port>_<db>.json`, one file per server) are no longer read and can be deleted.

### Output formats

`--format` chooses how the report is written to stdout:

| Format | Use |
|---|---|
| `text` (default) | Colored terminal output |
| `markdown` (`md`) | Source / Destination tables and fenced `diff` blocks, for reading and for pasting into a wiki, an issue or a chat |
| `json` | Stable structure for tools and scripts |

```bash
java -jar build/libs/altibase-compare.jar schema ... --format markdown > report.md
java -jar build/libs/altibase-compare.jar schema ... --format json | jq '.summary'
```

"Source" is the first server given and "Destination" the second. `--source-label` / `--target-label` (env `ALTIBASE_SOURCE_LABEL` / `ALTIBASE_TARGET_LABEL`) show a name, such as a host name, next to each server's address in the markdown and json reports.

The markdown report shows column changes as a table:

```
| Column | Change | Source | Destination |
|---|---|---|---|
| `STATUS` | type | `VARCHAR(20)` | `VARCHAR(50)` |
| `NEW_COLUMN` | added | — | `VARCHAR(100)` |
```

and source code differences (procedures, functions, triggers, views) as a diff block with `--- source:` / `+++ destination:` headers.

The json report has this shape (`version` changes only when the shape does):

```json
{
  "format": "altibase-schema-diff", "version": 1,
  "source":      { "label": null, "server": "...", "port": 20300, "database": "mydb", "extractedAt": "..." },
  "destination": { "label": null, "server": "...", "port": 20300, "database": "mydb", "extractedAt": "..." },
  "identical": false,
  "summary": {
    "total": 3, "onlyInSource": 1, "onlyInDestination": 1, "different": 1,
    "byCategory": { "table": { "total": 2, "onlyInSource": 1, "onlyInDestination": 1, "different": 0 } }
  },
  "differences": [
    { "category": "table", "schema": "...", "object": "...", "type": "different",
      "details": ["~ STATUS: type VARCHAR(20) → VARCHAR(50)"],
      "changes": [ { "column": "STATUS", "property": "type", "source": "VARCHAR(20)", "destination": "VARCHAR(50)" } ] },
    { "category": "function", "schema": "...", "object": "...", "type": "different",
      "details": ["source code differs"], "changes": [],
      "code": { "source": "...", "destination": "...", "diff": "--- source:... (unified diff)" } }
  ]
}
```

`type` is `only_in_source`, `only_in_destination` or `different`; `category` is one of `schema`, `table`, `index`, `constraint`, `trigger`, `procedure`, `function`, `sequence`, `view`. A column that exists on one side only has `null` on the other side. `extractedAt` is when the oldest part of that server's data was extracted, which can be older than the run when the data came from the cache.

### Exit codes

| Code | Meaning |
|------|---------|
| `0` | No differences found |
| `1` | Connection or extraction error |
| `2` | Differences detected |

## Data compare

```bash
java -jar build/libs/altibase-compare.jar data \
  --source-server 192.168.1.1 \
  --target-server 192.168.1.2 \
  --schemas GTPDB --format markdown > data-report.md
```

1. **count(1)**: `SELECT COUNT(1)` on every table of both sides (the two servers in parallel). Tables whose counts differ, and tables that exist on one side only, are reported.
2. **Row based compare**: for every table with `count(1) > 1` on either side, both sides are read sorted by primary key and merged in one pass, so memory use does not depend on the table size. Rows only in the source, only in the target, and rows with the same key but different values are reported. A table without a primary key is matched on the whole row.

| Option | Default | |
|---|---|---|
| `--schemas A,B` | all non-system | schemas to compare |
| `--tables T1,S.T2` / `--exclude-tables ...` | | limit the tables (`TABLE` or `SCHEMA.TABLE`); `*` and `?` are wildcards, e.g. `--exclude-tables 'POSITION_*_MONDAY,GTPDB.*_HISTORY'` (quote them so the shell leaves them alone; `_` is a plain character) |
| `--format text\|markdown\|json` | `text` | report format |
| `--no-row-compare` | | count(1) comparison only |
| `--row-compare-min-count N` | `1` | row compare tables with more than N rows (`0` also compares single-row tables) |
| `--only-differing` | | row compare only the tables whose counts differ |
| `--max-diffs-per-table N` | `100` | stop a table after N differences (`0` = no limit); the report says when it stopped early. With `--fix-sql` the scan is never cut short and N only limits what the report lists |
| `--replicated-only` | | compare only the tables that are in an Altibase replication (on either server) |
| `--fix-sql FILE` | | also write the SQL that makes the target equal the source, see below |
| `--fetch-size N` | `5000` | JDBC fetch size |
| `--show-values` | | include column values in the report |

Rows may hold customer data, so by default the report shows the **primary key** of a differing row and the **names** of the changed columns, not the values. Tables without a primary key are identified by a short digest (`row#<hex>`). `--show-values` turns values on; treat such a report accordingly.

### Replication

For every differing table the report says which replication it is in on each server (`source=R1, target=R2`), marks a replication that is not started `(stopped)` and one that covers only a partition or a row condition `(partial)`, and says `[not in a replication]` when it is in none. The summary counts the two groups, so the tables worth investigating stand out. Altibase only replicates tables that have a primary key, so a difference in a table without one, or in a table that is in no replication, is not a replication problem. The information comes from `SYSTEM_.SYS_REPL_ITEMS_` and `SYSTEM_.SYS_REPLICATIONS_` (a `SELECT`); if they cannot be read, the report leaves replication out and `--replicated-only` fails.

### Fix script

`--fix-sql fix.sql` writes the SQL that makes the **target** equal the **source** for every row the row compare found different:

- a row only in the target is `DELETE`d (in a table without a primary key, `... AND ROWNUM <= 1`, so one copy per extra row),
- a changed row is `UPDATE`d to the source values (only the columns that differ),
- a row only in the source is `INSERT`ed.

Per table the order is deletes, updates, inserts, then `COMMIT`. To repair the other direction, swap source and target.

```bash
java -jar altibase-compare.jar data ... --tables GTPDB.ORDERS --fix-sql fix-orders.sql
# review fix-orders.sql, then, on the target:
isql -s <target> -u sys -p ... -f fix-orders.sql
```

- The tool only **writes** the script; the compare connections are read-only and nothing is ever run for you.
- The script holds **row values**, which may be customer data. The file is created readable by its owner only; handle it like the data it contains. The report itself still shows no values.
- It starts with `ALTER SESSION SET REPLICATION = NONE;`, so the repair is not replicated on to the peer. Delete that line if the changes should replicate.
- With `--fix-sql` every table is scanned to the end, so the script is complete; `--max-diffs-per-table` then only limits what the report lists. Tables whose counts differ are always row compared, however small.
- What it cannot write is named in the script (and counted as "not generated") instead of being guessed: rows only in the source of a table with LOB or spatial columns (the columns are not copied), and values of types without a safe literal (`BIT`, `VARBIT`, `NIBBLE`, `NaN`/infinity). Deletes and updates of such tables are still written.
- Tables that exist on one server only are listed as "Not covered": the script changes rows, not tables.
- Floating point columns (`REAL`, `DOUBLE`) in a table without a primary key are matched exactly in the `DELETE`s; the script warns about it. Check that each delete removes one row.
- Use a UTF-8 client so non-ASCII text arrives unchanged. Strings with line breaks are written with `CHR(10)`/`CHR(13)` so every statement stays on one line.

Good to know:

- Counts and rows are read at slightly different moments on the two servers, and replication lags. On live systems expect transient differences; re-run, or compare during a quiet period.
- LOB (`BLOB`/`CLOB`) and spatial columns are left out of the row compare and listed in the report. Columns that exist on one side only are listed too; the rest is compared.
- The row compare relies on the server sorting the key the way the tool does (NULLs last, numbers by value, strings by code point). If a table's rows come back in an order the tool cannot follow, that table is reported as an error instead of producing false differences. Exit status is `1` when any table could not be compared; the report is still printed.
- Only `SELECT` statements are issued, and sessions are opened read-only and tagged `altibase-compare-data` in the server's session list.
- The json report has `"format": "altibase-data-compare"`, a `version`, a `summary` (`total` is the number of tables that differ by count or by row) and one entry per table.

## Example schema output

```
=== Altibase Schema Diff ===
  Source: 192.168.1.1:20300/mydb
  Target: 192.168.1.2:20300/mydb

--- Schemas ---
  - TEST_USER [source only]

--- Tables ---
  Schema: USER1
    ~ ORDERS [different]
        + NEW_COLUMN VARCHAR(100) [target only]
        - OLD_COLUMN INTEGER [source only]
        ~ STATUS: type VARCHAR(20) → VARCHAR(50)

--- Indexes ---
  Schema: USER1
    - ORDERS.IDX_ORDERS_STATUS [source only]
    ~ ORDERS.IDX_ORDERS_DATE [different]
        unique false → true

--- Constraints ---
  Schema: USER1
    + ORDERS.FK_ORDERS_CUSTOMER [target only]

--- Triggers ---
  Schema: USER1
    ~ TRG_ORDERS_AUDIT [different]
        enabled true → false

--- Stored Procedures ---
  Schema: USER1
    ~ UPDATE_STATUS [different]
        source code differs

--- Sequences ---
  Schema: USER1
    ~ ORDER_SEQ [different]
        MAX_VALUE: 999999 → 9999999

--- Summary ---
  Total differences: 4
    1 only in source
    1 only in target
    2 different
```

## Docker

Pull from [GitHub Container Registry](https://github.com/getmidas/altibase-compare/pkgs/container/altibase-compare):

```bash
docker pull ghcr.io/getmidas/altibase-compare:latest
```

Or pin to a specific tag: `docker pull ghcr.io/getmidas/altibase-compare:v1.0.0`

Run with environment variables:

```bash
docker run --rm \
  -e ALTIBASE_SOURCE_SERVER=192.168.1.1 \
  -e ALTIBASE_SOURCE_USER=sys \
  -e ALTIBASE_SOURCE_PASSWORD=manager \
  -e ALTIBASE_TARGET_SERVER=192.168.1.2 \
  -e ALTIBASE_TARGET_USER=sys \
  -e ALTIBASE_TARGET_PASSWORD=manager \
  ghcr.io/getmidas/altibase-compare:latest schema
```

Or with CLI arguments:

```bash
docker run --rm ghcr.io/getmidas/altibase-compare:latest schema \
  --source-server 192.168.1.1 \
  --target-server 192.168.1.2 \
  --schemas USER1,USER2 \
  --no-cache
```

To build locally: `docker build -t altibase-compare .`

## Requirements

- Java 25+
- Altibase JDBC driver (bundled in the fat JAR)

## License

GPL-3.0

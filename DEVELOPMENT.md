# Development

## Prerequisites

- **Java 25** — e.g. `brew install openjdk@25` on macOS, or [Eclipse Temurin 25](https://adoptium.net/)
- Make sure `java` on your `PATH` is Java 25 (or set `JAVA_HOME`)

## Build

```bash
./gradlew shadowJar
```

Produces `build/libs/altibase-compare.jar` — a fat JAR with all dependencies bundled.

## Test

```bash
./gradlew test
```

Uses JUnit 5. Test sources live under `src/test/java/`. CI runs tests on every push and PR via `.github/workflows/ci.yml`.

### Integration tests (real Altibase)

```bash
./gradlew integrationTest
```

Starts two Altibase servers with [Testcontainers](https://testcontainers.com/) from Altibase's own image [`altibase/a_plus_edition:7.3`](https://hub.docker.com/r/altibase/a_plus_edition) (`MODE=foreground`, which creates the database `mydb`; SYS password `manager`), loads the same tables into both with a few differences, and runs `data` and `schema` against them, through the Java API and through the command line. This is what checks the parts the H2 tests cannot: the JDBC catalog calls, primary keys, the server's sort order, NULLs and LOB columns.

It also covers the replication report (replications are defined on both servers with `REPLICATION_PORT_NO=30000` but never started, there is no peer) and the fix script: the script generated for a set of tables is run on the target and the compare is run again, which must then show no differences.

- Needs Docker. Without it the tests are skipped. The plain `./gradlew test` never needs Docker.
- The image is linux/amd64 only. On Apple Silicon it runs emulated, so the first start is slow.
- Use another version with `ALTIBASE_TEST_IMAGE=altibase/a_plus_edition:latest ./gradlew integrationTest`.
- Tests that need Docker are tagged `@Tag("integration")`.


## Run locally

From a pre-built JAR (download from [Releases](https://github.com/getmidas/altibase-compare/releases)):

```bash
java -jar altibase-compare.jar schema \
  --source-server <host1> \
  --target-server <host2> \
  --source-user <user> --source-password <password> \
  --target-user <user> --target-password <password>
```

From source after `./gradlew shadowJar`:

```bash
java -jar build/libs/altibase-compare.jar schema \
  --source-server <host1> \
  --target-server <host2>
```

With environment variables:

```bash
export ALTIBASE_SOURCE_SERVER=<host1>
export ALTIBASE_SOURCE_USER=<user>
export ALTIBASE_SOURCE_PASSWORD=<password>
export ALTIBASE_TARGET_SERVER=<host2>
export ALTIBASE_TARGET_USER=<user>
export ALTIBASE_TARGET_PASSWORD=<password>

java -jar build/libs/altibase-compare.jar schema
```

Or skip the JAR step entirely and run via Gradle:

```bash
./gradlew run --args='schema --source-server <host1> --target-server <host2>'
```

## Logging

Output goes to stderr. Use `--debug` or `--trace` for more detail:

```bash
java -jar build/libs/altibase-compare.jar schema --debug \
  --source-server <host1> --target-server <host2>
```

| Flag | Level | What it shows |
|------|-------|---------------|
| *(default)* | INFO | Schema counts, extraction time |
| `--debug` | DEBUG | Table/procedure/sequence/view names, per-schema timing |
| `--trace` | TRACE | Every column detail |

## Releases

Push a version tag to trigger the release pipeline (`.github/workflows/release.yml`):

```bash
git tag v1.0.0 && git push origin v1.0.0
```

This builds the fat JAR, attaches it to a GitHub Release, and pushes the Docker image to [GitHub Container Registry](https://docs.github.com/en/packages/working-with-a-github-packages-registry/working-with-the-container-registry) as `ghcr.io/<owner>/altibase-compare:<tag>`.

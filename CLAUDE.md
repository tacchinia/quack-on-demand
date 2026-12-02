# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & test commands

```bash
sbt run                 # run the manager (forks JVM - see "JVM forking" below)
sbt test                # run the full Scala test suite (~2802 tests)
sbt assembly            # build distrib/quack-on-demand-assembly-*.jar (UI is bundled in)
sbt "testOnly ai.starlake.quack.route.RouterSpec"        # one test class
sbt "testOnly *RouterSpec -- -z \"picks the least-loaded\"" # one test by name fragment
sbt scalafmtAll         # format (scalafmt 3.10, scala3 dialect, maxColumn 100)
```

`sbt test` in a git worktree: the forked test JVM finds `libduckdb` (needed by the native `libquackwire`) through the main checkout's `.duckdb` cache, because [build.sbt](build.sbt) points `DUCKDB_CACHE_DIR` there for forked tests unless already set (macOS SIP strips `DYLD_*`, so the loader path cannot help). When the native cannot load, the affected specs fail fast with the preload paths named instead of hanging.

Boot the manager from the uber-jar (with TLS cert auto-gen + Postgres reachability probe):

```bash
./scripts/run-jar.sh           # foreground
QOD_VERSION=BUILD ./scripts/run-jar.sh   # sbt assembly first
QOD_VERSION=LOCAL ./scripts/run-jar.sh   # newest distrib/ jar, no rebuild
./scripts/stop-jar.sh            # SIGTERM → wait → SIGKILL
```

On **Windows** the manager runs natively (no WSL/Docker) via PowerShell twins:
`scripts/run-jar.ps1` / `scripts/stop-jar.ps1`, and nodes spawn through
`scripts/spawn-quack-node.ps1` (a mirror of the bash spawn script: it starts
`qod-node.exe` with the init SQL on its stdin as UTF-8 bytes, and qod-node exits when
its wrapper does). Teardown uses `taskkill /T` so the `qod-node.exe` grandchild dies
with its wrapper. The native `quackwire.dll` is
bundled automatically whenever `libquackwire/binaries/windows-x86_64/quackwire.dll`
(and `windows-aarch64/quackwire.dll` for Windows on ARM64) exists in the checkout; the
JVM loads the one for its own `os.arch`, so an ARM64 host needs an ARM64 JVM and the
windows-arm64 DuckDB (`run-jar.ps1` picks the DuckDB build from the JVM's `os.arch`). The native client is the manager's only client to its nodes (the embedded
JDBC fallback, `QOD_NATIVE_CLIENT` and `QOD_NODE_DISABLE_SSL` were dropped with DuckDB 2.0, whose
JDBC disables Arrow export): `QuackNativeSupport.bootCheck` loads it early in `Main.bootManager`
and a platform with no bundled binary or a native that
cannot load refuses to boot, naming `os.name`/`os.arch`, the expected
`libquackwire/binaries/<platform>/` file and the `DUCKDB_CACHE_DIR` hint.
Each libquackwire binary embeds `quackwire-build-info:protocol=..;duckdb=..;duckdb_source=..;quack=..`
(set by `native/quackwire/CMakeLists.txt`, which probes the linked libduckdb); `bootCheck` compares it
with `/native/VERSION` and the loaded libduckdb and refuses a stale native, and
`scripts/release/quackwire-build-info.sh` checks the same marker on the files. A DuckDB pin bump
therefore needs every vendored native rebuilt (the host's locally, the others from the
`quackwire.yml` and `qod-node.yml` runs of the bump's commit) before it boots anywhere but the
host. `scripts/release/check-release-pins.sh` (workflow `release pins`)
keeps the pre-release JDBC and `mavenLocal` off main. The qod CLI caches DuckDB per release
(`<user cache>/qod/duckdb/<version>/{bin,lib}`, the `DUCKDB_CACHE_DIR` layout) and exports
`DUCKDB_CACHE_DIR` to the manager JVM on every launcher path, so the preload never depends on
`DYLD_*` (stripped by SIP from `/usr/bin/java`) or a baked rpath.

**DuckDB 2.0.** The engine is the v2.0.1 release and the JDBC is `org.duckdb:duckdb_jdbc:2.0.1.0` from Maven Central. `run-jar.sh` and the qod CLI provision the CLI and libduckdb from the release's `duckdb-cli-<platform>.tar.gz` / `duckdb-shared-libs-<platform>.tar.gz` (2.x asset names; 1.x shipped `.zip`s). `scripts/dev/build-duckdb-prerelease.sh` is obsolete: it deletes the cache it writes to, the release's included, so never run it.

**Boot problems are reported, never only logged.** A tenant-db whose DuckLake init is refused
for good (`PreInitMismatchException`: a dataPath or encryption disagreement with the catalog) is
blocked: reconcile never starts its pools. `PoolSupervisor.startupProblems` lists every blocked
tenant-db and every tenant-db whose federation blob failed to resolve; the boot banner then reads
`is up, with N problem(s)` and prints each under PROBLEMS (why, then each fix on its own unwrapped
line), and `/api/pool/list` reports the pools `blocked` with `statusDetail` (`poolBlockReason`).
A dataPath mismatch's fix is built from where the path came from (`dataPathBlockReason`): derived
from `QOD_DUCKLAKE_DATA_PATH` (the row names none, as a manifest import's rows can), the row's
metastore, or its create-time `dataPath`. Replica-local: an HA follower runs no DuckLake init.

**DuckLake migration.** Only the manager's DuckLake initializer attaches with `AUTOMATIC_MIGRATION`, and only when the catalog needs it (`DuckLakeInitializer.migrationPlan`, decided under its advisory lock): a catalog older than the latest DuckLake, or one at the latest dev version last migrated by another engine build (recorded in `qod_meta.ducklake_migration` in the catalog's database; `LatestDuckLakeVersion` is pinned by a spec). A current catalog attaches with no DDL. The initializer's catalog connections, the ATTACH's and the side connection that takes the init lock (`pg_advisory_lock` on `qod-ducklake-init:<db>`), carry `lock_timeout=5000`, so a held init lock (a node mid-spawn, another manager's init) times out too; a timeout is retry-later (`CatalogLockTimeoutException`, `PoolSupervisor.duckLakeInitPending`, retried by the leader's reconcile loop), never a blocking mismatch. Every connection the initializer opens to the catalog's Postgres has a 10 s connect timeout and keepalive (libpq 30/10/3 on the ATTACH's), and the JDBC ones a 20 s login and a 60 s socket timeout (`DuckLakeInitializer.catalogJdbcProperties`), so an unreachable server fails the init; the ATTACH's own statements have no answer bound beyond keepalive and their lock waits, so a catalog server that stays reachable but stops answering one holds the leader's init pass and, during a `database/create` (whose init runs inside a mutation), every restore on that replica, which keeps the leader's reconcile closed. Nodes, loaders and the demo seed attach as-is (DuckDB 2.0 attaches any catalog >= 1.0 without migrating). Migration is one-way: back up catalog databases before upgrading.

UI dev loop (proxies `/api/*` to `localhost:20900`):

```bash
cd ui && npm install && npm run dev
```

The UI is built into `src/main/resources/ui` by [project/UiBuild.scala](project/UiBuild.scala) as a resourceGenerator, so `sbt compile`/`sbt assembly` will run `npm ci` + `npm run build` automatically. `npm ci` runs when `ui/node_modules` holds no install or one older than `ui/package-lock.json` (npm's record of it, `node_modules/.package-lock.json`), so a pull or branch switch that changes the UI's dependencies installs them. There is no manual UI build step for a regular Scala compile.

## JVM forking (don't disable it)

[build.sbt](build.sbt) sets `Compile / run / fork := true` and `Test / fork := true` and adds `--add-opens=java.base/java.nio=ALL-UNNAMED` + `--add-opens=java.base/sun.nio.ch=ALL-UNNAMED`. Arrow Flight's `arrow-memory-unsafe` allocator reflects into `java.nio` internals; without forked JVM + the opens, Arrow crashes at class init under Java 17+. The assembly jar embeds an `Add-Opens` manifest attribute (JEP 261) so `java -jar` works without extra flags, and `Enable-Native-Access: ALL-UNNAMED` for the JNI loads JDK 25 would warn about. The manager needs JDK 25 or later (`MIN_JAVA_MAJOR` in the qod CLI). Both forks, the image, `run-jar.sh` / `run-jar.ps1` and the qod CLI's `build_jar_command` pass `--sun-misc-unsafe-memory-access=allow` (no manifest attribute covers it): Scala's lazy vals, Arrow and Netty use `sun.misc.Unsafe`, which JDK 25 warns about at every boot. The startup script also passes `-Darrow.allocation.manager.type=Unsafe` - without it Arrow auto-picks the netty allocator, which crashes with `NoSuchFieldError: chunkSize` because the assembly bundles a newer Netty than `arrow-memory-netty 14.0.1` reflects against. Both forks also pass `-Dio.netty.tryReflectionSetAccessible=true`, which `Main` sets itself before any Netty class loads (see "FlightSQL's memory" under "Limits on unauthenticated work"), so the suite runs the allocator production runs. The test fork also passes `-Dorg.apache.arrow.driver.jdbc.shaded.io.netty.noUnsafe=false`: the Flight SQL JDBC driver (tests only) shades Netty 4.2, which turns Unsafe off by default on Java 25+, and bundles only Arrow's Netty allocator, which needs it, so without the flag `FlightJdbcSpec` aborts in `BaseAllocator`'s static init.

## Architecture - the bits that span multiple files

The process is a single uber-jar that exposes **five** sockets (the fourth, the native Quack
front door on `:9494`, and the fifth, the node verdict listener, are described after the list; the
read-only REST data edge has no socket of its own and is served on the manager port, described
after them):

1. **Manager REST + React UI** on `:20900` ([ManagerServer.scala](src/main/scala/ai/starlake/quack/ondemand/ManagerServer.scala), Tapir + HTTP4s Ember). Endpoints live under `ondemand/api/*Handlers.scala`. The React SPA at `/ui/*` is served from `src/main/resources/ui` (built by the resourceGenerator above).
2. **Arrow FlightSQL edge** on `:31338` ([FlightEdgeServer.scala](src/main/scala/ai/starlake/quack/edge/FlightEdgeServer.scala) → [FlightProducerImpl.scala](src/main/scala/ai/starlake/quack/edge/FlightProducerImpl.scala) → [FlightSqlRouter.scala](src/main/scala/ai/starlake/quack/edge/FlightSqlRouter.scala)). TLS is on by default, cert auto-generated at `certs/server-{cert,key}.pem` if missing.
3. **Quack nodes** on `:21900-22500` - child processes spawned by [scripts/spawn-quack-node.sh](scripts/spawn-quack-node.sh) (local mode) or pods ([KubernetesQuackBackend.scala](src/main/scala/ai/starlake/quack/ondemand/runtime/KubernetesQuackBackend.scala)). Each node is a qod-node process (see "qod-node" below) serving DuckDB Quack, with a metastore env-var contract: `TenantDb.NodeEnvKeys` = `pgHost / pgPort / pgUser / dbName / catalogAlias / schemaName / dataPath / encrypted / createDatabase`, and nothing else of a metastore (tenant-admin input: `BASH_ENV`, `PATH` or `QOD_NODE_BIN` there once ran commands as the launcher's user). Every launcher passes only those keys and the metastore's own secrets (local spawn env, Kubernetes pod env, fleet assignment env, and `qod fleet join`'s overlay, `_NODE_ENV_KEYS`), dropping any other key with one ERROR per pool and key that says how to remove it (`NodeMetastore`); `database/create`, `database/update` and a manifest import refuse a key outside `TenantDb.KnownMetastoreKeys` (those minus the manager-stamped `encrypted`, plus `pgPassword` / `encryptionKey`) with `400 invalid_metastore_key` before writing anything, except that `database/update` takes a secret-named one (`TenantDb.SecretKeys`: no response shows it, an update leaving it out keeps it) sent empty, which removes it (`TenantDb.metastoreUpdateKeyError`). A manifest export leaves such keys out, one ERROR each, so it always imports back; it drops an encryption key silently, in any spelling (no export carries one). The secrets (`pgPassword`, `encryptionKey`, federation and object-store SQL, the node token and the node key: `NodeSecretFiles.Keys`) arrive as files under `QOD_SECRETS_DIR`, never as env vars, and the catalog password then rides a temporary DuckDB secret, never an ATTACH string (`CatalogPgSecret`). **`spawn-quack-node.sh` (or `spawn-quack-node.ps1` on Windows) is invoked by [LocalQuackBackend.scala](src/main/scala/ai/starlake/quack/ondemand/runtime/LocalQuackBackend.scala) - don't run it directly.** `LocalQuackBackend.defaultCommand` picks the script by OS: bash on Unix, `powershell.exe -File spawn-quack-node.ps1` on Windows (path from `spawnScriptWindows` / `QOD_SPAWN_SCRIPT_WINDOWS`).

4. **Native Quack protocol front door** on `:9494` ([QuackFrontDoorServer.scala](src/main/scala/ai/starlake/quack/edge/quack/QuackFrontDoorServer.scala) → [QuackFrontDoor.scala](src/main/scala/ai/starlake/quack/edge/quack/QuackFrontDoor.scala)): what a DuckDB client `ATTACH 'quack:host:9494' AS qod (TYPE quack, TOKEN 'tenant=..&pool=..&user=..&password=..')`es to. The token is the FlightSQL JDBC query string; the handshake is the Flight edge's ([EdgeHandshake.scala](src/main/scala/ai/starlake/quack/edge/EdgeHandshake.scala)); each statement runs through `FlightSqlRouter.executeWith` (the pipeline generalized over the node call) and is relayed to one raw node connection per statement ([QuackNodeLink.scala](src/main/scala/ai/starlake/quack/edge/quack/QuackNodeLink.scala)), the node's result bytes going back to the client untouched. Every PREPARE a link sends follows a fresh session handle (see "qod-node" below); any failure on a client transaction's link (a handle that fails, a statement lost in transport) ends that transaction like an admin kill (the link is disconnected, the pin dropped, the statement and every later one answered with an aborted-transaction error until the client's ROLLBACK, which is served on a fresh link; a client COMMIT lost after it was sent is answered as of unknown outcome instead), because the transaction cannot go on there: DuckDB 2.0 refuses every statement but ROLLBACK and COMMIT in an aborted transaction, the handle's CALL included, and a statement lost in transport may have run; anywhere else a refused handle is a retryable failure. Statements calling a `duckdb_*()` catalog function are soft-pinned to the node that served the session's previous one (`QuackSession.catalogNode`): the client joins its ATTACH-time schema and table listings on per-process oids, so split across nodes they yield a catalog with no tables. The manager never encodes DuckDB chunks; [QuackWire.scala](src/main/scala/ai/starlake/quack/edge/quack/QuackWire.scala) parses only headers and the small request messages and speaks Quack protocol 3 only (DuckDB 2.0 clients; a 1.x client gets `requires a DuckDB 2.0 client`). It admits a 2.0 client's `BEGIN TRANSACTION` and its INSERT data path (`scan_data_from_quack_client`, scoped to that client's own connection). Config block `quack-native` (`QOD_QUACK_*`), TLS off by default because the DuckDB client only speaks plain HTTP to loopback hosts. `QuackCompatibilitySpec` drives the real `duckdb` CLI and Python client end to end (cancelled without `duckdb` on PATH). Design: docs/superpowers/specs/2026-09-20-native-quack-front-door-design.md.

   The manager-to-node native client (libquackwire, on by default) holds a heartbeat lease on each node connection: `QOD_QUACK_NODE_LEASE_SEC` (default 30, floor 1; a heartbeat goes out every third of it). Node connections are released on error and on cancel. It is the only manager-to-node client: there is no embedded fallback. The same lease bounds each request of the health loop (`QuackHttpAdapter.probe`, its canary and its `enable_external_access` read, and `systemRead`, the engine stats, the federated attach check (`IcebergAttachVerifier`'s `runOnNode`) and authorization counters read after a healthy probe): a node that has not answered within it is not serving, so one that accepts and never answers fails the probe, and every check ends by itself. The bound covers the whole answer, its body included (`QuackProtocol.JdkHttpTransport`: `sendAsync`, a bounded wait, the exchange cancelled past it, which closes its connection), since the JDK's own request timeout stops once the headers arrive (JDK 25) and a node that sent them and stalled held the check. `HealthProbe` runs each check on a fiber of its own, at most `HealthProbe.MaxConcurrentChecks` (32) at once and one at a time per node process, so a slow node delays no other node's check; the tick launches its checks without waiting for them, and a loop that stops other than by cancel is started again. A statement's requests are never bounded. A connect to a node is bounded by `QuackProtocol.NodeConnectTimeout` (5 s), on this client and on the front door's (both HTTP/1.1 only), so a statement routed to the address of a dead server fails as not sent, and the router retries it elsewhere, within that bound.

5. **Node verdict listener** on the REST port + 1 (`QOD_INTERNAL_PORT`, `quack-on-demand.nodeAuthz.internalPort`; the chart's 20901; [NodeInternalServer.scala](src/main/scala/ai/starlake/quack/edge/authz/NodeInternalServer.scala)): the only place serving `POST /api/internal/authz/decide` and `/credentials`, in plain HTTP, so clients filling the REST port's slots cannot stop authorization. It binds loopback for a loopback decide URL, the URL's own address when that is a literal address of this host, else the REST bind address (`BootPreflight.internalBindHost`; no name is looked up). A call's body, up to 1 MiB, is read before its signature can be checked, as the signature covers it, so a client that reaches this port can hold a slot and about 1.4 MiB of heap per connection: at most 256 slots (`QOD_INTERNAL_MAX_CONNECTIONS`), a 5 s body deadline, a 10 s idle timeout. Keep clients off this port with the network: filling it stops authorization, and on Kubernetes with no NetworkPolicy any pod reaches it. `BootPreflight.checkInternalPort` refuses a port equal to another listener's or in the node port range.

**Read-only REST data edge** under `/data/v1` on the manager port `:20900`, plain HTTP like the rest of it, TLS being the reverse proxy's ([RestEdgeRoutes.scala](src/main/scala/ai/starlake/quack/edge/rest/RestEdgeRoutes.scala) → [RestEdgeHandlers.scala](src/main/scala/ai/starlake/quack/edge/rest/RestEdgeHandlers.scala)), off by default (`quack-data-edge` block, `QOD_DATA_EDGE_*`): `GET /data/v1/tenant/{t}/database/{db}/schemas[/{s}/tables[/{t}[/rows]]]`, JSON or CSV (`RestFormat.Documents`), `/rows` also streamed Arrow IPC or Parquet (`RestFormat.Rows`, below). `ManagerServer` mounts `RestEdgeRoutes` ahead of every other route (`dataEdgeRoutes`): every request whose first path segment is `data` is answered by the edge, a 404 included, so `/data/../api/...` or an encoded `..` never reaches a manager route, and any other request falls through to the manager untouched. Check order of every `/data/` request: the listener's own limits (connections, 431); a client the failed-auth throttle blocked, `429 too_many_auth_failures` with `Retry-After` before anything else, preflight included; a CORS preflight (204); the gates, `GET` only (405) and a `GET` with a body a 400 with `Connection: close`; at most `QOD_DATA_EDGE_MAX_CONCURRENT_REQUESTS` (256) requests being answered at once (`RestEdgeRoutes`' permit, held while the response is computed, up to a stream's first bytes, never while a body is written), past which `503 edge_busy`, so data traffic cannot take all of the manager listener's work; authentication (each failure of a request that presented a PAT or a JWT counted); the principal's in-flight slot; the page budget. A fresh `X-Request-Id` per request. **PAT or tenant-OIDC bearer** ([RestAuth.scala](src/main/scala/ai/starlake/quack/edge/rest/RestAuth.scala)): never the static key, a cookie or Basic; one 401 body for every credential failure; a bearer starting `qod_pat_` is always a PAT, a compact JWS (three non-empty segments, so never `alg=none`) goes to [RestOidc.scala](src/main/scala/ai/starlake/quack/edge/rest/RestOidc.scala), anything else or past `MaxTokenBytes` (8 KiB) is the 401; a superuser PAT gets the same 401 as garbage; the path tenant must be the token's; a PAT restricted on the `tools` axis must list the reserved name `rest` (`TokenRestriction.RestTool`, which no MCP tool may take). `RestOidc` (on the blocking pool: JWKS) verifies a JWT with the PATH tenant's own `TenantOidcRegistry.forTenant` authenticator only, after resolving the path tenant as a registered one (no registry growth from arbitrary paths), never the manager-wide chain (no provider, 401); a disabled tenant's token is refused before its provider is asked (401, counted, as `PatAuthenticator` refuses a disabled tenant's PAT); it refuses before any user lookup a name `IdentityNaming.userNameMayBindRow` refuses (blank, or from an unverified `email`), requires an `exp` claim, and binds only an enabled row of that tenant (`findUserForLogin`, never a tenant-less row); a provider that cannot judge the token (`BearerAuthProvider.verify` answering `BearerVerdict.Unavailable`: Nimbus' `KeySourceException`, i.e. the key set unreachable, malformed or its refresh rate-limited, which also covers a token naming an unknown key id inside the 30 s refresh window) is `503 auth_unavailable` with `Retry-After`, never the 401 and never counted by the throttle; at most `QOD_DATA_EDGE_MAX_OIDC_VERIFICATIONS_PER_TENANT` (16, capped at `maxConcurrentRequests`) verifications of one tenant run at once (a gate in `RestOidc` counting only registered, enabled tenants, an entry removed at zero), past which `503 auth_unavailable` at once (rejection `oidc_busy`, uncounted); its `RestPrincipal` carries `profile.tokenRoles` / `groups` (blank names dropped, never `profile.role`) and claims into `ExecCaller.jwtRoles` / `jwtGroups` / `jwtClaims`, hence `AuthzRequest`, unrestricted, `superuserAdmissible` false, connection id `rest-oidc-<userId>` (a PAT's `rest-<patId>`; a router session holds nothing role-dependent). The edge is a thin translator with **no policy of its own**: each request becomes ONE `SELECT` built by the pure [RestSql.scala](src/main/scala/ai/starlake/quack/edge/rest/RestSql.scala) (identifiers only from a `SELECT * ... LIMIT 0` schema probe, values only as `CAST(<SqlLiterals literal> AS <type>)`, three-part names from the router's `FlightSqlRouter.sessionPath`, `*` when no `select` names columns, never an ordinal) and runs through the routed executor ([RoutedExecutor.scala](src/main/scala/ai/starlake/quack/boot/RoutedExecutor.scala)) exactly like MCP `run_sql`, with `source = "rest-data"` (and OPA `client.edge = "rest-data"`; plain `rest` already means the admin REST API in the audit origin and the branch-creation probe in OPA) on the `ExecCaller` for audit and history. The schema probe runs on the unrecording executor (`recordExecution = false`, like FlightSQL's prepare probe), and a refused one is recorded once through `FlightSqlRouter.recordRefusedProbe` (#211); the data statement and the listings are recorded. A missing and an ungranted object answer the same 404 (a table with a deny-policy column too, since the probe's `SELECT *` is refused), and nothing about an object is answered before its probe at the current state succeeds: the target's misses (no pool, a pool the token excludes) are that 404 too, and the kind, the view history and the snapshot selector come after the probe. Only `asOf*` pins a DuckLake read to a snapshot (a second probe at it; the router's time-travel guard refusing it for a policy holder, the table's name history not stable, is `400 invalid_selector`, `ProtectedWriteGuard.isUnstableHistoryRefusal`, any other refusal there the 404); a current read carries no `AT` and its `X-QoD-Snapshot` is the latest snapshot when it did not move while the statement ran. A view gets no `AT` clause and `asOf*` on it is a 400 until `RestViewTimeTravelSpec` passes on a real DuckLake. `/rows` pages share a fifth of the heap (`RestPageBudget`: a data statement reserves twice `QOD_DATA_EDGE_MAX_RESPONSE_BYTES`, at most 64 MiB, keeps its body's buffer, and `RestEdgeRoutes` gives it back once the body is written; none free within the statement bound is `503 edge_busy`). **Streamed `/rows`** (`format=arrow` / `parquet`, `RestBody.Streamed`, chunked with no `Content-Length`): the row cap is the buffered one (fetch limit + 1, `CappedArrowReader` slices and records `more`); headers carry `X-QoD-Limit` (the effective limit, the paging signal that survives proxies) and `Trailer: X-QoD-Content-Range, X-QoD-Truncated`, whose values `RestEdgeRoutes` attaches from the request's `RestTrailers` slot after the last chunk (same truncation formula as buffered; the range goes under the edge's own name, `RestEdgeHandlers.TrailerContentRange`, because RFC 9110 6.5.1 forbids `Content-Range` in a trailer, while a buffered page keeps `Content-Range`). The byte cap never ends a stream cleanly short of its rows: past it the next read raises `ByteCapReached` and Ember drops the connection without the terminating chunk (overrun at most one batch plus framing; a single batch over the cap raises too); reached before the first byte, `400 invalid_parameter` on `limit`. The first batch (Parquet: first bytes) is pulled before the answer commits, under `ForcedReads.within` and `QOD_DATA_EDGE_MAX_STREAM_SEC` (600, at least the statement timeout) from the result's arrival (an ordinary 5xx, or 504); then `interruptWhen` the same deadline aborts. That deadline, not `QOD_DATA_EDGE_STMT_TIMEOUT_SEC` or a token's `stmtTimeoutMs` (which bound only the wait for the result), bounds a stream, as on FlightSQL: intended. `ForcedReads.abort` starts the unblock (closing `qr.rows`, the reader, never `qr`, whose close also gives back the node call's in-flight share, which therefore goes only with the body's final release after `settled`) on a fiber of its own and interrupts the read at once, since that close sends a DISCONNECT with no bound. A stream reserves the page budget's worst case and keeps until its body ends `2 * maxResponseBytes` for Arrow (`RestArrowWriter`'s sink copies each write once into an array of its own size, keeps nothing between batches, and charges dictionary batches and framing to the byte cap through `CappedArrowReader.charge`) or `RestParquetWriter.HeapBytes` (192 KiB) for Parquet, whose rows are off-heap; a body never started is released by the request's cancel (`orphaned`) or a watchdog (at least 30 s, at most the deadline), and `RestUnstarted` runs at once an action registered after that release (the metering), so such an answer is still counted. Parquet: `RestParquetWriter`, an in-process DuckDB (`RestParquetWriter.lockDown`: no spilling, `temp_directory` empty, 64 MB, one thread, external access off but the pipe's private directory, configuration locked) `COPY`ing a registered Arrow stream into a named pipe whose read end is the body; POSIX only (`available`, else 406), a slot of `parquetLimiter` (one per principal, `QOD_DATA_EDGE_MAX_CONCURRENT_PARQUET` (2) edge-wide, `429 too_many_requests`) taken right before the data statement. `ChainedQuackArrowReader` and `CappedArrowReader` tolerate a forced close from another thread mid-read (the reading thread releases the batches), and a reader closed before its end (an admin kill or a revocation between two batches) fails every later read instead of answering false, which every consumer reads as the end: a stream so cut aborts, for every consumer of a node result (FlightSQL included). **CORS** ([RestCors.scala](src/main/scala/ai/starlake/quack/edge/rest/RestCors.scala), `QOD_DATA_EDGE_CORS_ALLOWED_ORIGINS`, exact origins or `*` alone, refused at boot otherwise; empty = off and `OPTIONS` stays 405): only on what `RestEdgeRoutes` claims, never `/api`, `/mcp` or the UI; a preflight is a 204 granting `GET` with `Authorization, Accept` to an allowed origin (bare 204 otherwise); every edge answer, errors included, gets `Origin` merged into `Vary` (a preflight's also `Access-Control-Request-Method, Access-Control-Request-Headers`), and for an allowed origin `Access-Control-Allow-Origin` and the exposed headers; never `Allow-Credentials`; a blocked client's preflight is the throttle's 429, which a browser reads as an opaque CORS failure (intended: a blocked client costs nothing). **Metrics** ([RestEdgeInstruments.scala](src/main/scala/ai/starlake/quack/observability/metrics/RestEdgeInstruments.scala)): `qod_data_edge_requests_total{route,format,status}`, `qod_data_edge_request_seconds{route,format}` (timer, fixed buckets 5 ms to 10 min, to a streamed body's end), `qod_data_edge_rejections_total{reason=edge_busy|auth_failures|user_cap|parquet_cap|oidc_busy|auth_unavailable}`, `qod_data_edge_stream_aborts_total{route,format}`; fixed label vocabularies, no tenant label (a path segment any anonymous client picks); the handlers meter a route's answers and `RestEdgeRoutes` only what it answers without one, so nothing counts twice. **Abuse controls** (HTTP-layer, outside the policy pipeline, per replica): [AuthThrottle.scala](src/main/scala/ai/starlake/quack/edge/rest/AuthThrottle.scala) counts the 401s and the credential-judging 403s (`AuthThrottle.counts`) of requests that presented a PAT or a JWS-shaped bearer (`RestAuth.presentsCredential`; a request with no token, `Basic` or a bearer of neither shape costs no lookup and is never counted) per client key ([RestClientKey.scala](src/main/scala/ai/starlake/quack/edge/rest/RestClientKey.scala): the TCP peer; `X-Forwarded-For` only from a peer in `QOD_DATA_EDGE_TRUSTED_PROXIES`, walked from the right, a hop that is no address falling back to the peer, and when every hop is trusted the left-most, which a client inside a trusted range writes itself, so the list must hold only the proxies' own addresses, and boot refuses a /0 range in it; IPv6 per /64; deliberately not the fleet `ClientAddress`, which fails closed; boot prints a stderr warning while the edge is on and the list is empty (`RestEdgeConfig.noTrustedProxiesWarning`), and the first request carrying `X-Forwarded-For` from a peer outside it prints one more, once per process, naming no address (`RestEdgeRoutes.UntrustedForwardWarning`)), more than `QOD_DATA_EDGE_AUTH_FAILURES_PER_WINDOW` (20, at most 10000: each key keeps that many instants) in `QOD_DATA_EDGE_AUTH_WINDOW_SEC` (60) blocking for `QOD_DATA_EDGE_AUTH_BLOCK_SEC` (300; the crossing failure itself answers 429), counters and blocks each capped at `QOD_DATA_EDGE_AUTH_THROTTLE_MAX_ENTRIES`, each check dropping at most 32 ended blocks (`AuthThrottle.ExpiriesPerCall`) so its hold on the lock is bounded; the key is the client alone, not (client, tenant): a tenant segment is the attacker's to pick, so a per-tenant key would multiply a guessing run's budget by the tenants it names without stopping a deliberate run from blocking every tenant, and only `QOD_DATA_EDGE_TRUSTED_PROXIES` limits that blast radius; a success resets nothing, it never touches the account lockout, and a block writes one rate-limited `auth.rest.throttled` audit row (origin `rest-data`). [UserLimiter.scala](src/main/scala/ai/starlake/quack/edge/rest/UserLimiter.scala), keyed `(tenant, userId)` (a PAT's owner, so more tokens buy nothing), one ref-counted slot per request taken right after authentication: `QOD_DATA_EDGE_MAX_CONCURRENT_PER_USER` (4, at most `QOD_DATA_EDGE_MAX_CONCURRENT_REQUESTS`) answers `429 too_many_requests` (`Retry-After: 1`), its total (`maxConcurrentRequests`) full answers `503 edge_busy`: 429 is the caller over its own limit, 503 the edge full. Each node call retains a share until its result closes (`BoundedWait.closingLate`'s `beforeStart`, `releasingOnClose`), so a 504'd statement or a streamed body keeps the slot; the executor gets the caller without the token's `stmtTimeoutMs` (the edge's `timeoutFor` applies it as a bounded wait). `QOD_DATA_EDGE_STMT_TIMEOUT_SEC` must exceed `PROXY_RESUME_HOLD_TIMEOUT_SEC` (boot refuses otherwise) and an edge timeout on a pool that was cold answers 503 `pool_resuming`; `QOD_DATA_EDGE_MAX_RESPONSE_BYTES` cuts a page at a row boundary. Its endpoints are registered in `EndpointModules` for OpenAPI but served ONLY through `RestEdgeRoutes`, never among `ManagerServer`'s API routes, whose `apiKeyGuard` accepts exactly the credentials (session cookie, static key) the edge refuses. Exposure is the reverse proxy's: it publishes the `/data/` prefix alone, keeps volumetric rate limits, sends `X-Forwarded-For` and is listed in `QOD_DATA_EDGE_TRUSTED_PROXIES` (else every client shares its throttle key), lets `OPTIONS` through when CORS is on and sizes its read timeout for streams; in-cluster callers bypass it, and a NetworkPolicy cannot tell `/data/` from the admin API on the same port (README, "Exposing the data edge"). `RestEdgeEndToEndSpec` runs it against live nodes (cancelled without `duckdb` and its extensions), and with `RestEdgeHandlersSpec`, `RestParquetWriterSpec` and `ChainedQuackArrowReaderCloseSpec` needs the native DuckDB; `RestAuthSpec`, `RestOidcSpec` (an unreachable key set's 503, the verification gate, a disabled tenant), `RestFormatSpec`, `CappedArrowReaderSpec` / `RestArrowWriterSpec` (on the pure `PureArrow` fixture), `ForcedReadsSpec`, `RestCorsSpec`, `RestEdgeInstrumentsSpec`, `AuthThrottleSpec`, `RestClientKeySpec`, `UserLimiterSpec`, `RestEdgeRoutesSpec` and `RestEdgeRoutesWireSpec` (Ember on port 0: chunked body, trailers after the last chunk, abort after the first byte) run anywhere. Its connections are the manager port's, under that port's `QOD_REST_MAX_CONNECTIONS` and `QOD_REST_MAX_HEADER_BYTES`. Residuals, known and accepted: a tenant whose identity provider hangs (a tenant admin picks it) holds up to `QOD_DATA_EDGE_MAX_OIDC_VERIFICATIONS_PER_TENANT` of the edge's permits while Nimbus waits on its key set (up to 15 s each), so N such tenants hold N times that and can still bring the edge to `503 edge_busy` for everyone once they cover `maxConcurrentRequests`; a junk JWT to a tenant whose key set refresh is rate-limited gets the uncounted 503, at no fetch and no lookup; and a JWT refusal is answered faster for an unknown, disabled or provider-less tenant (no verification) than for one with a provider, and faster again before a user lookup, which tells an anonymous caller which tenants exist and have SSO (accepted: the tenant ids are not secrets, and the answers are the same 401).

**Limits on unauthenticated work** (docs/superpowers/specs/2026-11-01-unauthenticated-work-limits-design.md). `BoundedBody` reads a request body under a size and a time limit on REST, MCP and the node routes, in arrays of at most 64 KiB while it arrives (G1 gives a larger array whole regions, so one growing array cost twice its size while a client stalled), and refuses JSON nested past 256 levels (`BoundedBody.MaxNesting`, REST `400 json_too_deep`): circe's failure message prints the value it refused, its printer recurses per level and a `StackOverflowError` is fatal under `IOApp`, so 8 KB of `[[[...]]]` halted the JVM, inside any size limit and inside Tapir, where nothing can catch it. A request reading a body before a credential (:9494, public REST routes, node routes) refuses chunked framing with 411 before pulling it, as Ember rescans a chunk-size line per read. REST (`quack-on-demand.restLimits`, `QOD_REST_*`) applies it inside `apiKeyGuard`: 64 KiB on core public routes and 1 MiB on a module's public route (`QOD_REST_MAX_MODULE_PUBLIC_BODY_BYTES`), both read before the route; 16 MiB, after admission, everywhere else under `/api` and on `/mcp`; the guard reads no body outside `/api` (`/mcp` applies the limit itself), so a module route that reads one lives under `/api`. :9494 (`QuackBodyRead`) reads the message header first: a CONNECTION_REQUEST gets 64 KiB and 30 s, a message naming a live session 256 MiB (`QOD_QUACK_MAX_BODY_BYTES`) and 300 s (`QOD_QUACK_CONNECT_BODY_TIMEOUT_SEC` <= `QOD_QUACK_BODY_TIMEOUT_SEC` <= 86400, refused at boot otherwise), and anything else is answered from the bytes already read; with TLS on, its reads have a 60 s deadline, as Ember runs the handshake before its own timeouts start. `QuackCredentials` refuses a token of more than 32 `key=value` pairs before it decodes any.

An out-of-memory error is fatal to the manager, so what connections hold before any credential must fit the heap. Ember parses a request line and a header block into objects before any route runs and holds them for the whole request, about 40 heap bytes per wire byte, applying its limit to each: `QOD_REST_MAX_HEADER_BYTES` 8 KiB, `QOD_QUACK_MAX_HEADER_BYTES` 4 KiB, the verdict listener 4 KiB, answered 431 (`BoundedBody.headerLimitHandler`, total, since Ember calls it as a plain function on a failed parse). `ConnectionBudget` takes no more connections than fit a fifth of the heap, whatever `QOD_REST_MAX_CONNECTIONS`, `QOD_QUACK_MAX_CONNECTIONS` and `QOD_INTERNAL_MAX_CONNECTIONS` say (at 1 GiB 260, 431 (322 with TLS) and 145; at the chart's 2 GiB 520, 863 (644 with TLS) and 256), and boot prints a line when it takes fewer, saying only to raise the heap for the verdict listener, whose limits are constants. A manager with a module's public routes counts the larger of the REST public body limit and the module's (`ManagerServer.unauthenticatedBodyBytes`; 1 MiB by default, so 118 REST connections at 1 GiB and 237 at 2 GiB). A client that stops reading holds its response in memory until the idle timeout, so no anonymous route answers with a large copy per request: `MetricsEndpoint` shares one scrape for 4 s, written in chunks of at most 8 KiB, with a 30 s deadline on a response and 10 s on the wait for a scrape (503).

**FlightSQL's memory.** Arrow leaves gRPC's message and header limits at `Integer.MAX_VALUE`, so `FlightEdgeServer` sets them: 16 MiB per message (`PROXY_MAX_INBOUND_MESSAGE_BYTES`, `EdgeConfig.maxInboundMessageBytes`, whatever the method; gRPC answers `RESOURCE_EXHAUSTED` as soon as the length prefix arrives, before it holds any of the message, with or without credentials) and 64 KiB per header list (`PROXY_MAX_HEADER_BYTES`; a client that ignores the limit the server's SETTINGS advertise gets a GOAWAY, which `FlightEdgeLimitsSpec` pins with a hand-written HTTP/2 client). Direct memory was the other fatal path. Netty counted its buffers in the JDK's own direct budget (`java.nio.Bits`: `-XX:MaxDirectMemorySize`, the heap's size when unset), so anonymous calls stalled one byte short of a 16 MiB message, about 22 MiB of direct memory each, filled it, and an ordinary REST socket read then failed in `sun.nio.ch.Util.getTemporaryDirectBuffer` with an `OutOfMemoryError` on a compute thread, which halts the JVM: the image at the chart's settings exited with code 1 (`OOMKilled` false) within 25 s of 64 stalled calls and 300 anonymous REST threads. `NettyMemory.configure()`, the first statement of `object Main` (`NettyMemorySpec` pins that by reading the source and by starting a JVM without the flag), sets `io.netty.tryReflectionSetAccessible=true` before any Netty class loads. With the jar's `Add-Opens java.base/java.nio`, Netty then takes its no-cleaner allocator (`PlatformDependent.useDirectBufferNoCleaner`): it allocates with `Unsafe`, outside `Bits`, counts against `io.netty.maxDirectMemory` (the JDK's limit unless set) and fails the stream that asks past it. The same load leaves the JVM running with Netty pinned at its cap (the chart's 512 MiB, or 1 GiB at the JVM's own defaults); gRPC logs each refusal as `Transport failed` at INFO, below the `io.grpc` WARN clamp of `logback.xml`, so the default log shows nothing for most of them and, now and then, a Netty WARN naming `OutOfDirectMemoryError`. The Flight server is `grpc-netty` on `io.netty`; `grpc-netty-shaded` (a transitive dependency) is on the classpath too, reads a relocated property name and serves no listener. Direct memory can therefore reach twice `-XX:MaxDirectMemorySize`, Netty's and the JDK's each, and `-Dio.netty.maxDirectMemory=<bytes>` bounds Netty's alone: 64 clients sending 15 MiB messages took a 4 GiB container to 3.0 GiB at the JVM's own defaults. `Main.bootManager` prints `NettyMemory.SharedWarning` on stderr when `NettyMemory.separate` is false (a `-cp` launch without `--add-opens=java.base/java.nio=ALL-UNNAMED`, or an operator who set `io.netty.tryReflectionSetAccessible=false` or `io.netty.maxDirectMemory=0`).

**FlightSQL before a credential.** gRPC holds a stream's headers until its client ends it, queues a call before any interceptor runs and has no limit of its own on streams, and Arrow runs a DoPut on a thread that waits for its first message past the client's disconnect. On the 0.11.0 image, with no credentials and on one connection, the container was killed out of memory between 36,000 and about 54,000 DoPuts of HEADERS alone, and 40,000 GetFlightInfo streams holding 60 KiB of headers gave `OutOfMemoryError` and a process that stayed up and answered nothing. So nothing before a credential is unbounded. `AnonymousCallGuard`, a gRPC interceptor that Arrow's `headerAuth` runs ahead of (a credential that fails never reaches it), refuses a call with no credentials with `UNAUTHENTICATED` unless its method is `GetFlightInfo` or `DoGet` and it is not compressed (`ListFlights` answers `UNIMPLEMENTED`: pyarrow's `wait_for_available()` takes nothing else for an answer), holds at most `PROXY_MAX_ANONYMOUS_CALLS` (256, then `UNAVAILABLE`), and refuses a message past `FlightProducerImpl.MaxAnonymousCommandBytes` (4 KiB) and what wraps it as it arrives; `FlightProducerImpl.refuseAnonymous` then serves only `CommandGetSqlInfo` and `CommandGetXdbcTypeInfo`, what the ODBC driver behind Power BI and Excel asks for before it replays its bearer. `ConnectionProbation` wraps gRPC's protocol negotiator (an `@Internal` API, as nothing public binds a client that never acknowledges SETTINGS; `FlightEdgeLimitsSpec` pins it) and holds each connection, until a call on it passes `headerAuth` with a credential, to at most 8 streams open (`MaxStreams`), 16 created (`MaxTotalStreams`), `PROXY_MAX_HEADER_BYTES` + 16 KiB read (`readBudget`, 80 KiB, plus one read buffer of slack, then it stops reading until proof or the timer: autoRead off and `read` dropped, both needed, as `Http2ConnectionHandler` and `SslHandler` ask for a read after every read), 60 s (closed from the pipeline's first context, as gRPC's own close waits for every stream), and a place among at most `PROXY_MAX_UNAUTHENTICATED_CONNECTIONS` (1024) and no more than fit a tenth of the heap at `heldBytes` (2.66 MiB with TLS, 4.61 MiB without: 76 and 44 places at 2 GiB, 38 and 22 at 1 GiB; computed from field counts, not measured), one past that being closed at once, before TLS. A first statement larger than the budget pauses there until its credential is checked. Once all decoded streams have finished on the server side, a still-paused connection sends GOAWAY so the client can reconnect. The timer still bounds how long the connection can remain open. DATA on a stream refused past a limit closes the connection (Netty keeps no record of a refused stream; GOAWAY), which is how a real client's next call ends past 16 streams, and it then reconnects. A call waiting for a thread keeps its headers whatever became of its connection (up to 108 KiB, and about 60 KiB for a 20-byte HEADERS frame, as gRPC decodes a `-bin` value into one array per comma-separated piece and HPACK references it for a byte), and the pool (`FlightEdgeServer.boundedExecutor`, `PROXY_FLIGHT_THREADS`, 512, at least 16) has an unbounded queue, so a stalled pool would let reconnects fill the heap: while more tasks wait than `ConnectionProbation.maxBacklog` (the pool's threads, and no more than fit a twentieth of the heap; a waiting call whose client left counts twice), a new connection is closed at once, with or without a credential. A connection that has shown a credential does not count and is touched by none of this; it shares event loops, the pool and the direct memory budget with everyone, so a flood can slow it. `FlightProducerImpl.acceptPut` checks the session first, then takes one of `PROXY_FLIGHT_THREADS / 4` slots (`tryAcquire`; `UNAVAILABLE` "too many concurrent updates; retry") and one 30 s deadline, by interrupt (`TIMED_OUT`), over the wait for the first message and the drain, which stops at 16 MiB (`INVALID_ARGUMENT`; each batch counted as at least 1 KiB). JDBC and ADBC half-close at once; Arrow Java's literal `FlightSqlClient.executeUpdate` reads its answer before it half-closes, so it gets `TIMED_OUT`.

A tenant admin picks an issuer, and anyone can then call the routes that talk to it, so nothing an issuer serves may halt the manager (a hanging one can hold FlightSQL's threads: "Known and accepted" below). `BoundedHttp` reads its answers, and OPA's, under a size limit and a deadline over the whole exchange, over HTTP/1.1 only (the JDK's HTTP/2 reader queues frames with no bound: one anonymous request halted the manager), with a client of its own for each exchange, shut down when the exchange ends (the JDK keeps a connection whose response headers it refuses for as long as the client lives, the pool of a kept client has no size limit so a key set redirecting to new addresses left a connection per hop, and a client shut down under exchanges still running on it leaks their sockets; so a client kept for its origin let anonymous callbacks exhaust descriptors and halt the manager), and at most 128 exchanges at once, half to any one origin (256 for OPA; past that it fails at once, and `OidcDiscovery` does not remember that as a failure). The known price is a TIME_WAIT on the manager's host for each exchange: on Linux, sustained exchanges to one identity provider or OPA instance above about 470 a second run out of local ports unless `net.ipv4.tcp_tw_reuse=1`. Errors quote no status line or body of a server's answer, only its status code, as the status line of whatever a URL names would be a network probe; a discovery body that is no JSON is answered with one fixed text (`OidcDiscovery.NotJson`), since the parser's own failure quotes the start of it. `shutdownNow` needs JDK 21: `BootPreflight.checkHttpClientShutdown` prints a warning on stderr at boot on an older one (`BoundedHttp.canShutdownNow`). `OidcDiscovery` refuses a document whose `jwks_uri`, `token_endpoint` or `authorization_endpoint` is not an absolute http(s) URL (`isHttpUrl`), or whose field, or the issuer URL, is over 2048 characters (`MaxFieldChars`, `MaxIssuerUrlChars`), as a failure naming the field and never its value; a failure is remembered for 10 s and a document for a day. `OidcBearerAuthenticator.authenticate` runs under `TooDeep`, since a signed token can nest a claim deep enough to overflow its printing. Its JWKS retriever has 50 KiB and 5 s, and no `file:`. A logout writes a row and calls Starlake only for a live session; a refused `sso_required` login writes one row a minute per tenant, and a denied SSO redeem one a minute (`publicDenialAudit`); `AuditRecorder.restAs` strips control characters (a tab or line break reads as a space) and caps `actor`, `tenant` and `target` at 256 characters (`MaxNameChars`) and each `detail` value at 1024 (`MaxDetailChars`).

Known and accepted (spec section 12): a connection flood can still fill the slots of :20900 and :9494 (4 to 17 requests or, on a TLS :9494, handshake packets per second), which in fleet mode also stops the servers' heartbeats (they stay on REST; their nodes are unroutable after `heartbeatTimeoutSec`, 30 s); a tenant admin rotating several hanging issuers and an anonymous flood can make another tenant's SSO login fail while they last; a YAML manifest nested about 1000 levels overflows its parser and halts the manager, but `manifest/import` is superuser-only. On :31338: about 1.3 silent connections a second (60 s each) keep new connections out at a 2 GiB heap with TLS; a flood of wrong passwords holds Flight threads in bcrypt (password checks have no gate), and bearer tokens naming a tenant whose identity provider hangs park them on one JWKS lock (Nimbus' `CachingJWKSetSource`, up to 15 s each, the lock held 10 s in every 30), so either stalls FlightSQL for every tenant while it lasts, `maxBacklog` keeping it off the heap; `DatabaseAuthenticator.verifyPassword` holds one of its 5 connections through bcrypt and gives up after 5 s, so clients retrying a wrong password keep a correct login from being checked (it reads `AuthFailure.Unavailable`: Flight `UNAVAILABLE`, REST `503 auth_unavailable`, never a failed login, as a `SQLException` says nothing about the password), and those 5 connections are also all that limits bcrypt today, so removing the hold needs a gate on the checks; a client with a valid login is held to none of these limits and can still fill the heap; behind an HTTP/2 proxy probation applies per upstream connection, so once that one has shown a credential only `AnonymousCallGuard` binds calls with no credentials, and what waits for a thread has no limit there; no refusal here is logged or counted.

A FlightSQL request flows: `client → FlightProducerImpl → AuthenticationService → FlightSqlRouter.execute (policy holders' guard, metadata filter; column and row policies are signed into the handle and applied by the node) → StatementClassifier (READ/WRITE/DDL) → Router.pick(snapshot, kind) → QuackHttpAdapter (session handle, then the statement) → child node's /quack HTTP endpoint → qod-node's parse screen and plan decision (verdict from the replica's DecideRoute / AuthzDecider) → Arrow stream back through Flight`. The node's verdict is the only table, function, setting and file check: the gateway has none of its own (in-engine authorization Phase D). Every FlightSQL request (and every REST / MCP statement through `FlightSqlRouter.execute`) runs on a node connection of its own, so a transaction lives within one request: `execute` refuses a request that leaves a transaction open or commits / rolls back one it did not open (`FlightSqlRouter.transactionControl`, `400`-class `BadRequest` naming the native front door), and `BEGIN; ...; COMMIT` sent as one request runs and leaves the session with no transaction state. Interactive transactions are the native front door's (it holds the link). A transport failure outside a client transaction is retried once on another node only when the statement never left (`notSent` on `QuackError.Transient` / `NodeOutcome.Transient`: no connection, a refused or unanswered session handle, a draining node) or is a lone read (`FlightSqlRouter.repeatable`); any other statement (a write, DDL, a batch, `BEGIN; ...; COMMIT`) may have committed before its answer was lost and is answered INTERNAL "outcome is unknown" (`FlightSqlRouter.outcomeUnknown`), never sent twice. Prepare never runs an `EXPLAIN ANALYZE` or a write answering with rows (`RETURNING`, a WITH-headed write): their schema is advertised absent (`PrepareStrategy.Unprobed`). A dictionary-encoded column (DuckDB exports every ENUM so, at any depth) is streamed and announced as its values (`DictionaryDecoding`, `FlightProducerImpl.shownSchema`), as the Flight SQL JDBC driver reads indexes as values (#420), with the Flight SQL type name `ENUM` (only the driver's `getColumns` reads it); a reader that wraps a node's result must forward `lookup` and `getDictionaryIds`, which Arrow's base class answers only once it initialized itself. A metadata call's stream carries the schema its FlightInfo announced (`FlightProducerImpl.underAnnounced`), as ADBC refuses a difference; `getStreamCatalogs` lists no `memory` catalog, so a client that starts from the catalog list, as Power BI does, shows nothing of a memory database. Tests for the routing core ([RouterSpec.scala](src/test/scala/ai/starlake/quack/route/RouterSpec.scala), [StatementClassifierSpec.scala](src/test/scala/ai/starlake/quack/route/StatementClassifierSpec.scala), [FlightSqlRouterSpec.scala](src/test/scala/ai/starlake/quack/edge/FlightSqlRouterSpec.scala)) exercise this without the Flight wire.

### qod-node (the node process)

Every node is a qod-node process ([native/qod-node](native/qod-node/)): our own executable on the
unmodified official DuckDB release library (the shared libduckdb on Linux and macOS, the release
static libraries on Windows), the host the in-engine authorization work builds on (design:
docs/superpowers/specs/2026-10-23-in-engine-authorization-design.md). The spawn scripts hand it the
init SQL on stdin (`--init -`), never on disk; it runs it statement by statement and carries on past
a failing one, as the DuckDB CLI did, and does the strict steps itself: the node's secret directory
first, then `INSTALL` / `LOAD quack` (right before the first init statement that restricts the node's
file or network access, so after the trusted statements that
set `custom_extension_repository` / `extension_directory`; else after the init SQL), `remote_pushdown`
put back into `disabled_optimizers` if a trusted init statement dropped it, the parse screen and
`quack_serve`, with the token, the node key and the init nonce it reads from `QOD_SECRETS_DIR` (an
ephemeral directory it removes once read; the spawn script removes it too on every exit). The init
stream's first line is `-- qod:init-nonce <nonce>` (`QOD_INIT_NONCE`, fresh per start); qod-node
refuses to run any init SQL when it is missing or differs from the nonce it read. It has no CLI
dot-commands, so init SQL needs no dot-command screen. It exits when its
wrapper does (`--parent-pid`) or on SIGTERM; a stop while it is still starting ends it at once. A
failing init statement is logged with DuckDB's error minus the `LINE n:` statement excerpt (init SQL
carries credentials).

Spill folders: qod-node requires `--spill-dir` (the per-node folder the spawn script chose; qod-node
sets it as `temp_directory` before the init SQL) and `--node-dir`, and accepts `--marker`
(`<rest-port>-<hex boot id>`, checked at parse). Before every init statement, trusted and tenant alike,
and once after, it compares `temp_directory` with `--spill-dir`: a superuser's other value gets a
per-node leaf, `<value>/qod-spill.<marker>.XXXXXX` (`qod-spill.XXXXXX` with no marker), recorded as a
new line of `<node dir>/spill.path` and then set (`spill_dir.cpp`, `main.cpp`). Checking before each
statement matters: once anything spilled into a folder, DuckDB refuses to switch away from it and the
node would never start. Missing parents and the leaf are made with mode 0700; every pre-existing folder
of the path, a followed link and every folder of its real path must be owned by root or the node's own
user (on Windows every link, junction or mounted folder is refused), and a value holding a line break
is refused, else the node stops at start with `cannot create the spill directory under <folder>`. The
spawn scripts own cleanup: on stop and in the stale sweep they remove every line of `spill.path` after
the first, read against `<node dir>/cwd` when relative, only when it names a real directory owned by
this user (Windows: owner SID, Administrators when elevated; `Directory.Delete`) whose name matches
`^qod-spill\.([0-9]+-[0-9a-f]+\.)?[A-Za-z0-9]{6}$`; `SpillLeafPatternSpec` pins that the pattern agrees
in qod-node and both scripts. Anything that starts qod-node in serve mode (a test helper such as
`LiveQodNode` included) must pass both flags.

Every statement the manager sends a node runs for a verified principal. Before each PREPARE on a node
connection (a relayed client statement, a stamp prelude, a COMMIT) the manager sends its own PREPARE
`CALL system.main.qod_session('<handle>')`: a session handle `<base64url JSON>.<hex HMAC-SHA256>` naming
the principal (`NodePrincipal`; `System` for probes, stats, attach checks, Iceberg metadata,
maintenance, merges, front-door admin results and RoutedExecutor's system caller), the node, the pool,
a single-use nonce and a 60 s expiry, signed with the node's key (`NodeKeys`: `HMAC-SHA256(secret,
"qod-node-key/v1/" + nodeId)`). The call is qualified, like the screen, so that no macro a session
creates in its default catalog or temp schema can shadow it. The key reaches qod-node as the secret
file `QOD_NODE_AUTHZ_KEY` and the id as `QOD_NODE_ID` (`--node-id`); the secret is `QOD_NODE_KEY_SECRET`
when set (at least 32 characters, identical on every replica), else one value generated on first boot
and kept in the control plane (`qodstate_node_authz`, Liquibase `0047`), so rotating it means restarting
every node. Unless `QOD_NODE_KEY_SECRET` is set, whoever can read the control-plane database (backups,
dumps, read replicas) can mint a handle for any principal on any node. `QOD_INTERNAL_URL` (the replica
URL carried in every handle, which nodes call for verdicts; `quack-on-demand.nodeAuthz.internalUrl`)
defaults to `http://<QOD_POD_IP>:<internal port>` when the pod IP is set (the Helm chart sets it from
the downward API, so each replica names itself), else `http://127.0.0.1:<internal port>`.
`BootPreflight.checkInternalUrl` refuses, before any socket opens, an unset one in fleet mode (each
replica's own address on the servers' private network, never a load balancer or an address several
replicas share), a loopback or unspecified host on Kubernetes (`kubernetes` or `k8s`, any loopback
form `inet_aton` reads; a hand-written manifest must set `QOD_POD_IP` or `QOD_INTERNAL_URL`), and any
URL qod-node's parser (`ParseHttpUrl`) refuses: not lowercase `http://`, user info, a query or
fragment, a bad port. It also refuses an explicit URL naming the REST port, which no longer answers
nodes. Boot prints
`node decide URL: <url> (listening on <host>:<port>)`. The chart fails on `env.QOD_INTERNAL_URL` at
any replica count (its Service has no verdict port), on `env.QOD_INTERNAL_PORT` and on
`env.QOD_POD_IP`; its NetworkPolicies let node pods reach the manager pods on TCP 20901 (the verdict
listener, where every call authenticates with the node's key), whatever `networkPolicy.ingressFrom`
says, in the release namespace only.

qod-node checks the handle in its parse screen (`qod_screen`, installed as
`quack_authorization_function`, which refuses any PREPARE on a connection with no current principal)
and in `qod_session`'s bind (nonce, one principal per connection), and a `post_bind` hook refuses
every statement on a quack connection without one. A refused handle drops the connection unsent
(retryable). The health probe's canary runs a handle-less `SELECT 1`: a node that answers it is
unhealthy and never routed to. A node process enters routing only once this replica's probe has seen
its canary refused for want of a handle, which the probe records on the tracker entry of that very
process (`NodeLoadTracker.probed`'s `enforcing`, read from the verdict by `ProbeVerdict.enforcing`):
until then the process reads `not_checked`, whatever else says it is healthy, and the first-check
loop asks it again. A canary that ran (`Unenforced`) withdraws it, and only another refusal admits it
again: a statement's success (`served`) clears a probe's failure but never admits a process. An
inconclusive canary (a timeout, a 5xx: `ProbeVerdict.Unverified`, healthy) admits nothing and
withdraws nothing, so a serving node does not flap. A node started before session handles does not
know `qod_session` and is never routed to either. Nor is a node of an earlier node protocol, on any backend: the handle's
`v` is 12 (`NodeHandles.Version` = qod-node's `kHandleVersion`, node protocol 14), and such a node
refuses every handle of another version, the probe's included (and a protocol 14 node refuses theirs).
The handle carries a required `task` (`NodeTask`): `""` for an ordinary statement, and `"facts"` for
the facts call of the distributed engine ("Distributed queries" below), which qod-node answers with the
statement's plan facts (format 6, `kPlanFactsVersion`: each filter operator's
column-against-constant conjuncts as `terms`, each get's `rowFiltered`, which the hash leaves out,
`merge` on a projection's column that is the first non-NULL of two columns of its own type
(`COALESCE(a, b)` or its two `CASE` forms; "Windows and full joins split by key" below), and
`shares`, the candidate shared scans ("Shared scans" below), described after the root;
`plan_facts.hpp`: the statement planned again without the node's policy insertion, DuckDB's
optimizer restricted to `FactsOptimizerHandling`'s allowlist) once it was decided like any
statement, one row under the column `plan_facts`; a facts call does not run the statement. A handle
naming `"plan"`, the earlier splitter's planning call, is refused: that call went with its `split_*`
code and the `__qod_split` catalog every node attached at start (node protocol 13).
`split.engine.PlanFacts` reads a facts answer and `split.engine.EnginePlanner` plans it into a
`StageGraph` (format version 3: stages, the gets each reads whole or by range and the key ranges
each read keeps, hash, broadcast, gather and range exchanges, and `shared`, the shares a run takes)
or a reason to stay on one node, reading the `engine` block (`QOD_ENGINE_*`) plus
`QOD_SPLIT_SMALL_TABLE_BYTES` and `QOD_SPLIT_MAX_OVERLAP` ("Distributed queries" below).
`"stage"` runs one task of a distributed run under the handle's `stage` directive (`StageDirective`: the
run, the exchanges it sends with their partitions, the partitions it reads with the rows each holds, and
the facts call's `clock`, and the `compression` of the streams it sends), every statement of the
task under that clock (`ClockPin`) and with the bind-time settings that could change its rows held at
DuckDB's defaults (`SettingsPin`, `default_collation` included; a facts call made while another of
them differs is refused `session_setting`, and one that reads a string under a
`default_collation` is refused `collated_column`):
only such a session binds `qod_input` and `qod_exchange_send` (`stage_functions.hpp`, over the node's
in-process `ExchangeStore`), and `qod_plan_write(spec)`, the system principal's, renders every task's
statement from a stage graph (`stage_sql.hpp`). Each pin sets a setting only where it differs from what
the session reads: a task on its node's own clock, on a node reading every pinned setting at its default,
binds the principal's row and column policies, which refuse every session setting but `schema` /
`search_path`, and any other task is refused for a policy holder, as one node refuses a session's own
`SET`. On each node a
run belongs to the principal of its first task there that binds either relation (`ExchangeStore::Claim`).
A send may name its receivers (`to`: each node's id, exchange address and partitions, and a credential
minted under that node's key, `exchange_tokens.hpp`); rows for another node go as Flight streams
(`exchange_flight.hpp`, one DoPut per sender and partition, its row count last, admitted from the
credential in its call headers before any message is read, each message at most 64 MiB) to that node's
exchange port (`--exchange-port`), which takes them only for a run the manager opened there with
`qod_exchange_open('<directive>')` (signed under that node's key) and drops them at
`qod_exchange_close('<run>')` or the directive's expiry, after which the run takes nothing more there for
an hour or its expiry, whichever is later (every attempt runs under a run id of its own); a stream cut
short appends nothing, so its reader gets `exchange_incomplete` (`exchange_node.hpp`). Only Linux and
macOS builds serve the exchange (`QOD_NODE_EXCHANGE`, Arrow C++ with Flight from
`native/qod-node/cmake/build-arrow-flight.sh`; marker `exchange=true`); Windows builds say
`exchange=false`. Windows nodes carry no distributed engine at all (`QOD_NODE_ENGINE`, off and refused on
Windows): no exchange store or expiry, none of its functions, and a handle naming a task is refused.
The exchange port is the node port plus one on every runtime (`ExchangePort`), so a node port is at
most 65534: the chart refuses a larger `quackNode.port` and a Kubernetes manager a larger
`QOD_K8S_QUACK_PORT` at boot (`BootPreflight.checkKubernetesNodePort`; `qod fleet join --node-port`
does not check it yet). The local
`PortAllocator` leases pairs when the binary serves the exchange, Kubernetes pods and Services name the
two ports `quack` and `exchange`, `qod fleet join` refuses a qod-node without it and passes the port on
(fleet servers must reach each other on both ports; the single-host deploy spaces its workers two ports
apart), and the chart opens `networkPolicy.nodeExchangePort` between node pods.
Restart every node after upgrading. What a principal may do is decided on
the node (below).

A handle lives 60 s and the node checks it at each bind, so a write that may run long sends one PREPARE
per statement, each after a handle of its own: a stamped write (`QuackHttpClient.queryStamped`: the
stamp, the statement, the COMMIT, which fires when the result is read) and the merge
(`QuackHttpAdapter.sendAll`). A table restore and an undrop are stamped writes: one statement under
its own commit message (`ExecCaller.commitMessage`), so the replace may run as long as
`restoreTimeoutSec` (`undropTimeoutSec`). A write that names its commit message is stamped whatever
`QOD_STAMP_WRITES` says (the knob governs the `flightsql <verb>` stamp of client writes) and its stamp
is never best-effort: a restore's commit fence matches that message and both settle a lost answer by
it. `QuackHttpClient.queryStampedRequired` sends nothing when the stamp fails (a transient failure is
`notSent`, so the router may try another node; a node's own refusal is not retried), and the router
refuses a named write no stamp applies to (`QuackHttpAdapter.NoStamp`). A client write's stamp stays
best-effort (`queryStamped`). A replace that outlives the bound is cancelled and rolls back when its
statement answers, so no COMMIT can land after a timeout. A restore's COMMIT fires when its result is
read (`WriteResults.drain`, whose failure says by its type whether the node itself refused,
`nodeRefused`). A statement that failed before the COMMIT is a refusal (409 `concurrent_write` or 502
`restore_failed`) and the fence row comes off. Every end of the COMMIT (a clean answer, a lost one (a
broken connection, a 5xx), the node's own error, a timeout) is settled by the catalog first, by the
restore's own commit message, which also names `newSnapshot`: a node's error says what the node saw, not
what the catalog's Postgres did, and a connection to the catalog lost during the metadata COMMIT can
leave that commit durable. Found is landed; a catalog that cannot be read is `restore_outcome_unknown`
(check the table before retrying); absent is a refusal only when nothing can land (the node itself
refused the COMMIT, or a timeout cancelled the call before any COMMIT went out) and
`restore_outcome_unknown` otherwise, never a refusal, since a COMMIT may be in flight (a kill leaves one
on another thread) or in DuckLake's retries and a read can beat it. The fence row stays armed on every
unknown outcome: a late COMMIT is still held to the table state the restore validated and cannot erase a
write committed meanwhile, and a leftover row matches only that restore's own message. An undrop's
`undrop_outcome_unknown` is the same idea without a fence: a timeout or a failure reading its result's end
is settled from the catalog too. Found is success. A catalog that cannot be read is
`undrop_outcome_unknown`, and so is an absent commit with a table now holding the target name, since
another writer may have created it. An absent commit with no such table is `undrop_failed`, though after a
lost answer a COMMIT still in flight can land; it says `retryable` and "nothing was committed" only when the
node itself refused the COMMIT because DuckLake gave up on its retries. A restore answers that refusal `409
concurrent_write`, like the fence's (`MergeDecision.retriesExhausted`).

**Node-side authorization (node protocol 14).** A non-superuser statement is decided on what
DuckDB resolved for it, on the node, before it runs, and nowhere else. The parse screen re-parses every PREPARE with
DuckDB's own parser and refuses what binding would already do outside the node (IMPORT, CONNECT,
DESCRIBE / SHOW / SUMMARIZE of a table or query (the listing forms such as SHOW TABLES stay), PRAGMAs
off a read-only list, the fresh-connection functions,
`query()`/`query_table()` with a non-literal argument; a literal one is screened like the statement,
at any depth), any call-shaped name the generated classification does not list or classes superuser,
anywhere in the text, and, in every slot DuckDB evaluates while binding (SET values,
table-function and PRAGMA arguments, LIMIT/OFFSET, COPY options, AT clauses, ...), any function not
classed allowed and `nextval`/`setval`/`currval`; every location a statement names (file readers,
COPY, ATTACH, IMPORT, EXPORT, LOAD) is sent to the manager as a `kind = screen` description before
binding. Replacement scans are off for such a session (`ClientConfig::use_replacement_scans`, no SQL
reaches it): `FROM 'x.csv'` is "table not found". Every node opens with `remote_pushdown` in
`disabled_optimizers` (DuckLake-on-Postgres folded constant calls before `post_bind`).
A DuckLake read at any snapshot (current, `AT (...)`, the change feed) is described as the table its
stable id names now (DuckLake keeps one oid per table id), under its current names, columns matched
by field id, `renamed: true` when the statement wrote an old name (the decider then refuses it to a
principal with column or row policies); a table dropped since is judged, for a non-superuser, under its
last live name (`dropped: true`; a replace is followed to its successor, `replaced: true`) while no live
table or view holds that name, and refused once one does. Nested schemas (DuckDB 2.0, DuckLake 1.1) are
not supported: every statement on an entry of one, a read of one's table at any snapshot and a `DROP
SCHEMA` of a schema holding one are refused to every principal (`Unsupported("a nested schema")`).
Every principal, superusers and the manager included, is refused SET / RESET of
`disabled_optimizers`, `enable_optimizer`, `debug_disable_optimizer`,
`quack_authentication_function` and `quack_authorization_function` on a quack connection (`QoD:
<name> cannot be changed`, the describer's `IsLockedSetting`); only a trusted init statement can
touch them, and qod-node puts `remote_pushdown` back after the init SQL.
Every principal but the system one is refused a statement naming a catalog whose name starts with
`__qod_` (`DuckDbCatalogs.ReservedPrefix`, qod-node's `kReservedCatalogPrefix`, ASCII case folded):
the parse screen refuses an identifier a `.` follows (`ReservedCatalogNamed`; a table alias so named
too, an accepted over-refusal), and post_bind a plan that reads, writes, creates, drops, attaches or
detaches in one (`ReservedCatalogRefusal`: `QoD: catalog <name> is reserved`), before any verdict.
A trusted init statement naming one is skipped and logged by position (`ReservedInitStatement`), as
is an ATTACH with neither an alias nor a literal path. A stored database whose catalog alias starts
with it is blocked (`PoolSupervisor.reservedAliasBlock`: reconcile starts none of its pools, the boot
banner and `/api/pool/list` report it); a stored federated source so aliased stays, every node
skips its ATTACH, and the boot banner reports it under PROBLEMS (`PoolSupervisor.startupProblems`,
its database not blocked).
`post_bind` describes the bound plan (objects with access and read columns, functions, settings with
the scope DuckDB applies, control operations; canonical JSON, fingerprint = SHA-256) and walks the call
names as written, in the client text and transitively in every view, secure view, macro, table macro
and stored expression the statement reaches (generated columns read, defaults of write targets, CHECK
constraints, triggers), resolved as DuckDB resolves them: a name that resolves to a
non-built-in entry or that the classification does not list is refused. `pre_optimize` describes the
plan again, so an extension's own plan rewrite cannot slip past; `OnFinalizePrepare` refuses anything
that reached it without a verdict and `OnRebindPreparedStatement` rebinds when the principal or policy
version changed. The node asks the replica named in the handle: `POST /api/internal/authz/decide`
(`DecideRoute`, on the verdict listener, never in OpenAPI, CLI parity or
`McpCoverageSpec`), body signed with the node key (`X-QoD-Node`, `X-QoD-Signature`), answered with a
verdict in the handles' wire format (`<base64url JSON>.<hex HMAC>`). `AuthzDecider` judges with the
effective set the handle was minted for (`MintedHandles`, by nonce, kept 5 min past expiry; an unknown
nonce is a retryable refusal): superusers and the system principal never call it; always-on rules
(superuser-only functions and settings, global scope, writes or DDL in `system`, the
`__ducklake_metadata_*` catalogs, extension operators; the temp catalog always allowed); objects by the
tenant's ACL mode through the existing grant matching or OPA (`OpaInput` gains `columns`, `via`,
`locations`); every function and setting by classification (`native/qod-node/functions.json` and
`macros.json` from qod-node, `src/main/resources/authz/function-classes.tsv` and
`setting-classes.tsv`; an unknown one is refused "function <name> is not classified"); files by
`LocationChecker`; PAT `branchOnly` and attenuation. There is no switch: enforcement is always on.
The statement-text functions (owner ruling D30): the decider refuses `current_query()` (the
`pg_catalog.current_query` macro binds to it), `duckdb_prepared_statements()` (the
`pg_catalog.pg_prepared_statements` view inlines to it) and both `pg_catalog` names to a principal
holding any column or row policy, whatever table the policy names, wherever the plan reaches them
(a direct call, a view or secure view body, a generated column, a default, a CHECK, a `query()`
literal, a `SET VARIABLE` value, a `LIMIT` / `OFFSET`), before OPA is asked
(`AuthzDecider.statementTextUnderPolicies`, `StatementTextFunctions`: `function <name> is not
available to principals with column or row policies`, `view <name>` for the view, permanent), a rule
kept from when the gateway rewrote a policy holder's statement with the policies' expressions (the
node now applies the signed policies and leaves the statement's text as the client sent it); the
gateway's `StatementTextScreen` refuses the same names in the client's own text of a column-policy
holder's statement and of every policy holder's write or batch (`ProtectedWriteGuard`). Principals without policies
keep `current_query()` and `duckdb_prepared_statements()` (`pg_catalog.pg_prepared_statements` is
refused to every non-superuser outside a secure view by the node's name walk); superusers keep all
four. For the same reason every node error answered to such a principal (neither a superuser nor the
system principal) loses DuckDB's excerpt of the statement (`LINE <n>:` to the end of the caret line
under it, `policy.StatementExcerpt`, decided by `withheldFor` on the effective set): the router
strips it in `readNodeError` (first try and retry; both doors' prepare-time errors, MCP, REST, the
FlightSQL prepare probe, history and audit read that text), the native front door strips it from an
ERROR_RESPONSE it relays to a later FETCH or SEND_DATA (`QuackStatement.excerptWithheld`,
`QuackWire.mapErrorMessage`, which also drops the `position` and `location` entries of its extra
info, `StatementExcerpt.OffsetKeys`, every other byte kept; an answer it cannot read is replaced by
`StatementExcerpt.Unreadable` and logged at ERROR), a JSON error (`errors_as_json`) loses its
`position` and `location` members, and a `RewriteScope` refusal of the rewrite is answered without
what it quotes of it (`RewriteScope.withoutDetail`; the full reason is logged at ERROR, the default
level, as one line, control characters shown as `?`). Principals without policies keep the excerpt. A bind-time slot in stored SQL is a residual
(below).
`BootPreflight.checkRetiredSettings` (decision 28) judges the removed settings, from the variable or
else its `quack-flightsql.acl.*` / `quack-flightsql.nodeLockdown` path: `QOD_ACL_ENABLED` and
`QOD_NODE_LOCKDOWN` set to off (`false`/`no`/`off`) refuse boot, any other value boots with a stderr
warning that it is enforced regardless; `QOD_ACL_FILTERED_METADATA` and `QOD_ACL_DIALECT` refuse boot
at any value; `QOD_API_KEY` and `QOD_ADMIN_ROLE` (renamed `QOD_ADMIN_KIND`) only warn. Warnings go to
stderr, never the logger, whose default level is ERROR. A plan
verdict lives 60 s (an OPA tenant's: its OPA cache TTL,
at least 5 s) and is cached per node (LRU, `QOD_AUTHZ_CACHE_ENTRIES`, default 10000) by principal,
policy version, session context and fingerprint (statements that differ only in constants share
one); screen verdicts are never cached. Decide timeout `QOD_AUTHZ_DECIDE_TIMEOUT_MS` (default
2000). The manager reads both (`quack-on-demand.nodeAuthzLimits`, refused at boot outside qod-node's
ranges, 1 to 60000 ms and 0 to 10000000 entries) and forwards them to every node on every runtime:
the local spawn env, the Kubernetes pod env and the fleet assignment's `authzLimits`
(`NodeAuthzLimitsConfig`); a node never inherits them from elsewhere. A timeout, an unreachable
replica or a 503 is `QoD: authorization unavailable, retry`, ended with a marker ` (qod-retry
<nonce>.<mac>)` bound to the statement's handle nonce and the node key; a request too large for the
verdict listener (past 1 MiB, `kMaxDecideBodyBytes` = `DecideRoute.MaxBodyBytes`, refused on the node
before any call) or one it refuses as malformed is a refusal, not an outage. The gateway treats
`authorization unavailable, retry` as a retryable outage only when the marker is one it minted for that very statement on that node
(`NodeKeys.marksUnavailable`, from the statement's own record, never `MintedHandles`, so a
context-expired 503 stays retryable), and strips it; anything else that reads so is a denial. A
verified one is Flight `UNAVAILABLE` for a single statement, and the native front door answers with
the same text; a multi-statement submission so refused is answered `INVALID_ARGUMENT` "not retryable
as a whole: the statements before the refused one may have run" (`FlightSqlRouter.BatchNotRetried`).
Every other node refusal reads `QoD: <reason>`, is permanent and is booked as a denial
(`FlightSqlRouter.isNodeRefusal`: Flight `UNAUTHORIZED`, `access denied: Permission Error: QoD:
...`, history status `denied`, a `data-denial` audit event). qod-node
resolves a `QOD_INTERNAL_URL` host name once per 30 s per name (single-flight, stale addresses served
for 1 s after a failed refresh), outside the decide deadline. The policy version is
`qodstate_tenant.policy_version` (Liquibase `0050`, values from the global
`qodstate_policy_version_seq`), bumped by the plpgsql trigger `qod_bump_policy_version()` on every RBAC
table and on the tenant's ACL and OPA columns (`0051` adds `qodstate_tenant_location`, `0052`
`qodstate_user_s3_credential`, which bumps the user's tenant; `0054` adds
`qod_bump_every_policy_version()`, which bumps every tenant, on a change to the data-path deny set:
`qodstate_tenant_db` and `qodstate_managed_prefix`), carried in every handle
with `ctx`, the SHA-256 of the session's authorization context (JWT roles and groups, a PAT's
restriction, the pool, every claim of a bearer token), so a restricted token never reuses a full
session's verdict, and with `path`, the session's default `<catalog>.<schema>` (the router's USE
prelude), signed. A secure view's body runs with its owner's rights (`via` on its objects and
functions) and only for reads; a boundary is refused while the session holds a temp entry other than a
table, sequence, index or DuckDB's own pivot enum, a `SET VARIABLE` variable, a session setting other
than `schema` / `search_path`, a path other than the handle's, or when its definition holds an
unqualified table, a plain view, a non-built-in type, `query()`, a time-travel read or a call that
resolves outside the system catalog. The gateway's text screens, its table-ACL check
(`PostgresAclValidator`, `OpaValidator`, `StatementValidator`) and its file screens are gone (Phase D,
decision 29). What the manager still refuses before a node sees a statement: for a principal holding
column or row policies only, `ProtectedWriteGuard` (`edge/policy`, decision 27), which never rewrites:
on a column-policy holder's statements and on every policy holder's write or batch, the parse screens
(a quoted identifier holding a dot, a catalog-reaching call such as `query()` / `query_table()` or a
SQL-valued SET, an ambiguous two-part name headed by an attached catalog, a batch that moves the
schema or search path), a write or a batch reading a protected table, and a write to a row-policy
table other than a plain INSERT, which the node refuses; on a row-policy holder's lone read only the
change-feed and time-travel name checks, the node applying the row policies; for a principal the
metadata filter rewrites for, a rewrite reaching anything the original did not (`RewriteScope`); for
every caller, a client data scan off the native front door
(`FlightSqlRouter.clientDataScanRefusal`); and, for a principal the metadata filter changes (a
row-policy holder included, whose `duckdb_tables()` estimates it withholds), a COPY it cannot read
alone (`FlightSqlRouter.copyListingRefusal`). For tenant principals the gateway rewrites `DESCRIBE`,
`SHOW <table>`, `PRAGMA table_info` / `show`, `SUMMARIZE <table>`, `SHOW TABLES` and `SHOW ALL
TABLES` into SELECTs over the filtered listings plus a read of the object
(`RefusedForms`), and has the node evaluate a computed file location (`ComputedLocations`, a File
function's first argument or COPY's `TO (<expr>)`, at most 4 KiB) as the principal and substitutes the
literal, so the full screen judges it; any failure leaves the statement as written (inside a native
front door transaction the evaluation runs on the transaction's own link, and a failing evaluation, a
NULL or a non-text value aborts the transaction, as DuckDB would; a gateway refusal of it leaves the
transaction open).

**One session path.** A pool's unqualified table names resolve in one place,
`FlightSqlRouter.sessionPath`: `<catalog alias>.<schema>`, the alias being `TenantDb.catalogAlias` of
the resolved metastore (`catalogAlias`, else `dbName`, which `effectiveMetastoreFor` fills with the
database's name, or `memory` for kind=memory) and the schema the tenant-db's `defaultSchema`, else
`schemaName`, else `main` (issue #112). The USE prelude sends it, every handle signs it as `path`, and
the gateway's policy steps (`ProtectedWriteGuard` / `RewriteScope`, the metadata filter,
`RefusedForms`) qualify with it through `FlightSqlRouter.nameDefaults` (`defaultsOf`); nothing
reads a tenant-db's `defaultDatabase` for resolution (`PoolState` has no such field), so the gateway
and the node can never qualify one name differently. A `defaultDatabase` may only name the alias:
`database/create` and `database/update` (REST and MCP alike) refuse any other value with `400
default_database_mismatch` (`TenantDb.defaultDatabaseError`, compared ignoring case; an update leaving a
stored one and the catalog alone passes). A manifest import keeps the row and drops such a value, one
ERROR per row naming tenant and database (`ManifestImporter.defaultDatabasesDropped`), so a backup
always restores. A stored one is ignored, left out of a manifest export with one ERROR, and reported
at boot with one stderr `WARN:` line per row (`DefaultDatabaseReport`). Reach a federated catalog's
tables by their alias.

Files by path, for non-superusers (decisions 15, 18, 23). **S3 only with keys of the user's own.**
Every user registers credentials for a scope `s3://<bucket>/` or `s3://<bucket>/<prefix>/` (whole
segments, a lowercase bucket, never an access point alias) from their profile session or PAT: REST
`POST /api/profile/s3/list|add|remove` (on the profile allowlist), `qod profile s3 list|add|remove`
(the secret and a session token only from stdin or a prompt), the profile page. Rows are in
`qodstate_user_s3_credential` (Liquibase `0052`, one per user and scope, at most 32 per user:
`too_many_credentials`; the secret write-only, `secretSet` on responses, redacted in `toString` and
logs; not in manifests; deleted with the user). A tenant admin lists and removes their own users'
credentials (`POST /api/user/s3/list|remove`, `TenantScopeCheck`, `qod user s3 list|remove`, the admin
user view), never adds one; MCP lists and removes only (`list_my_s3_credentials`,
`remove_my_s3_credential`). An endpoint other than AWS's own must be listed in
`quack-on-demand.userS3.allowedEndpoints` (`QOD_USER_S3_ALLOWED_ENDPOINTS`: `host[:port]` for TLS,
`http://host[:port]` for plain HTTP; empty means AWS only). A scope at or under a data folder that
counts against the user is refused when added (`400 scope_in_data_folder`) and again at use, through
one function, `LiveLocationRules.foldersAgainst`, at add, in the statement's rules and in the
credentials a replica serves. A folder of a row holding complete keys of its own
(`TenantDb.holdsOwnKeys`, not on the managed store's key nor the manager's own, `QOD_S3_ACCESS_KEY_ID`, its branch's parent holding them too) counts
against the users of that row's tenant only; anything else against every non-superuser: QoD placed,
managed storage or a branch of it, a superuser's row signing with the manager's keys, a local path,
`DataFolders.Unplaced`, a path a row merely states. So do these, whatever the row holds: several rows at
one path when one does not qualify (else each one's tenant), a path a holder left (a drop, keys cleared)
within `RecentMs`, a managed prefix within retention; a store read that fails gives no list, so no
verdict. A location several folders cover is refused if any counts against the user.
`namedDataPathTaken` and `409 data_path_taken` keep the whole set (`LiveLocationRules.dataFolders`),
whoever owns it. **On a bucket tenants share, a user's own keys reach another tenant's folder holding
its own keys wherever the store allows them, for reads and writes; the store's key permissions are what
protects it.** A node holds no secret of another tenant's row. A change of a row's keys moves every
tenant's policy version (`0057`). Every handle carries `creds`, the
SHA-256 of the user's credential ids and update times (empty for none); when it differs from what a
node connection last installed, or a client ROLLBACK undid those secrets, `qod_session` fetches the set
from the handle's replica (`POST /api/internal/authz/credentials`, `CredentialsRoute`, mounted beside
the decide endpoint and signed the same way, honored only for a handle that replica minted
(`IssuedHandles`), answered in the verdicts' signed format and bound to the digest), keeps it per
principal and digest for 5 minutes, and installs one connection secret `qod_uc_<id8>` per credential
(DuckDB's `connection` secret storage: invisible to other connections, transactional, every s3 key
named so no session setting fills one in). A failed fetch refuses the statement, retryable, and no
statement runs on that connection until a prelude succeeds. A user's `s3://` URL is admitted only
under one of their own scopes and outside every data folder that counts against them; one that a node secret of its own (an
Iceberg catalog's `qod_ice_*`, an operator's) would sign over the user's is refused on the node. The
keys travel manager to node signed, not encrypted, like the node token: a private network is
required. The keys sit in plaintext in the control-plane database (`qodstate_user_s3_credential.
secret_access_key`, `session_token`), so its backups and replicas carry them. Superusers are not
restricted by these rules, but the node's own keys no longer sign for them outside the data path: they
use credentials they registered, or a secret they create.
**Local folders are tenant-authorized** (`qodstate_tenant_location`, Liquibase `0051`, kind `local`
only; REST `POST /api/tenant/location/list|add|remove` (superusers and the tenant's admins; an `s3://`
location is refused, `400 invalid_location`), `qod tenant location list|add|remove`, MCP
`list_tenant_locations` / `add_tenant_location` / `remove_tenant_location`, the tenant page of the UI,
manifest `tenants[].locations`): an absolute POSIX folder under `<root>/<tenant>/`, `root` being
`QOD_TENANT_FILES_ROOT` (`quack-on-demand.tenantFiles.root`; unset = no local folder can be authorized;
a Windows path cannot be stored, so Windows nodes admit no local folder). No path may lie under any
database's data path (every tenant's, branch siblings, managed prefixes within retention), compared
on whole segments; relative paths, empty, `.` and `..` segments, percent-escapes and globs in a stored
folder are refused; the node resolves the deepest existing ancestor of a path (symlinks included)
before the check, but does not judge links below it (CONTRACT item 33): through a glob segment
(DuckDB expands one with `stat()`, following links) or a COPY with `PARTITION_BY`,
`PER_THREAD_OUTPUT` or `OVERWRITE` (its directory walk follows linked directories), a symbolic link
inside an authorized folder can lead out of it. Keeping tenant folders free of symbolic links is an
operator duty, uploads that preserve links (`rsync -a`, some SFTP clients) included; users cannot
create links with SQL. The stakes: such a link can point into any tenant's data folder, and a COPY
with `OVERWRITE` deletes files under its target. A data path the checker cannot place
on the node (a relative one off the local runtime, or `DataFolders.Unplaced`: a DuckLake or
duckdb-file row with no data path while the default metastore has none) denies every local location
to every tenant. Every other scheme (`http(s)`, `gs`, `az`, `r2`) is refused to non-superusers. Not
covered: an attached Iceberg catalog's raw warehouse files (decision 21); a node reads whatever files
its catalog lists, so the manager prints one stdout `WARN:` line per `iceberg_rest` source (`IcebergSourceWarning`, whose advice is `QOD_NODE_ALLOW_LOCAL_FILES=false`: disabled ones too, from `FederatedSourceHandlers.createSource` on a create or a change, and from `BootPreflight.warnIcebergSources` at each boot, never at node spawn), naming the source and nothing of its connection. An Iceberg catalog that
neither vends credentials nor has `awsCredentials` reads its table data with each reading user's own
keys. Iceberg tables on S3 are read-only through QoD for every principal, superusers included, until
upstream duckdb-iceberg signs its commits with connection secrets (DuckDB v2.0.0 commits manifests
without them, and qod-node installs every registered credential `IN connection`: HTTP 403 at
commit). An Iceberg source's `awsCredentials` carry no
S3 endpoint, so an S3-compatible (non-AWS) warehouse is read only with users' own keys or vended
credentials. A change of the default metastore's `dataPath`
in the configuration bumps no policy version: restart the nodes after one.

**Credential refresh under the lock-down.** A `PROVIDER credential_chain` secret created with
`REFRESH 'auto'` (`qod_data_s3`, an Iceberg source's `qod_ice_<alias>`) stores its options in
`refresh_info`. httpfs and iceberg renew it by replaying them through the provider, which the aws
extension refuses once `enable_external_access` is false (`QOD_NODE_ALLOW_LOCAL_FILES=false`); they
log that only at DEBUG and keep the old keys, so every read fails once the session token expires.
On such a node only, qod-node renews these secrets itself (`credential_refresh.cpp`): after the init
SQL it records every such TEMPORARY secret and checks that a private in-memory DuckDB loads the aws
and httpfs extensions and accepts its credential-network settings (the node's extension policy and
`extension_directory`, no install; when it cannot, the node does not start, so the launcher sees the
failure at once and not hours later as failed reads). After init SQL the refresher captures an owned
snapshot of the database-wide AWS HTTP transport and proxy settings, including proxy credentials.
When `aws_network_calls_via_duckdb` is on, it also captures the selected httpfs transport, TLS,
timeout, retry and header settings. Each private database applies the snapshot globally, with the
settings' validation and callbacks, before resolving credentials; an AWS-type secret also loads
httpfs when that transport is selected. Setting values are never included in configuration errors.
This network snapshot is fixed for the node's lifetime: restart nodes after changing their startup
network configuration. The credential chain itself is still resolved on each refresh.
15 min before a secret's credentials expire (every 4 min when they name no expiry;
when they expire sooner, every minute, or after half their remaining life when that is shorter) it
creates the secret again with the recorded options in such a database, which keeps external access
and is closed after each refresh, and installs the result as a static secret of the same name, type,
scope and storage, without `refresh_info`. The install checks, in its own transaction, that the
secret still holds the keys the refresher last saw: a secret a superuser dropped or replaced after
start is left as it is and no longer renewed (logged). A failure keeps the current keys, logs
`cannot refresh the credentials of secret`, and is retried after a minute. So is a chain that hands
out no keys for a secret that has some (with `VALIDATION 'none'`, as `qod_data_s3` has, a credential
source that is down hands out none instead of failing); for a secret without keys (a node without
credentials) it is asked again after 15 min. An expiry from 2100 on (`kNoExpiryFromMs`) reads as
none: the AWS SDK gives credentials that report no expiry `time_point::max`, which the aws extension
stores as it is, and an EC2 instance profile's are among them (the SDK drops the expiry the instance
metadata service sends), as are static keys; read as an expiry, that value put the first refresh
centuries away. The 4 min stay under the 5 min by which an instance publishes new credentials
before the old ones expire, and an unchanged answer installs nothing. `credential_refresh_imds` runs
it against a loopback stand-in for the metadata service. Every due secret starts its resolution independently,
with at most one outstanding attempt per secret, so a slow or failed source never delays another
secret's renewal or ends the node. Completed answers wake the refresher immediately. A chain that
has not answered within a minute is logged once and its answer used when it comes; the warning
does not start a duplicate attempt, and stopping the node does not wait for it. So a
`credential_process` that never exits leaves its secret unrenewed until the node restarts, and
nothing more is logged when the keys the node holds expire. Retries run on the steady
clock, refreshes before an expiry on both clocks. A node with such a secret in PERSISTENT storage
does not start: the refresher installs only temporary secrets. Residual: a statement, or a native
front door transaction, that started before an install keeps reading the secret it started with
(DuckDB's catalog MVCC), so one still open when those keys expire fails its later reads; nothing
renews them for it, as the old secret's `refresh_info` replay is refused under the lock-down and the
installed one has none.

**Node S3 hardening (decision 23).** Every node opens with `enable_external_file_cache` and
`enable_http_metadata_cache` false (both are node-wide and keyed by path, so a session could read
bytes another user's keys fetched). Nodes hold no unscoped `quack_s3` any more (only the manager's own
embedded DuckDB in `DuckLakeInitializer` does): the data path signs with `qod_data_s3` (the manager's
`QOD_S3_*` keys, or `PROVIDER credential_chain` after `INSTALL aws` / `LOAD aws` when there are none)
or the database's own `qod_db_store`, scoped to the data path and its branches' `<path>__br_` prefix
(a branch node: the parent's and its own), every key named; `quack_azure` exists under the same two
rules (only on a row with no `objectStore`, scoped to those data scopes), from the manager's
`QOD_AZURE_CONNECTION_STRING` or, without one, `PROVIDER credential_chain` when either of
`QOD_AZURE_CREDENTIAL_CHAIN` (default `workload_identity`) and `QOD_AZURE_ACCOUNT_NAME` is set.
Both are `CloudSettingKeys`, so never an inherited secret, checked raw by `AzureCredentialChain` at
boot and again by the spawn scripts. A path whose authority holds no '.' (`az://<container>/`,
`abfss://<container>@<account>/`) names no account: with the chain and no `QOD_AZURE_ACCOUNT_NAME`
the azure extension throws an internal error at the first data read that invalidates the node's
DuckDB, so boot refuses such a default data path, a create such a row (`400
azure_account_required`), boot blocks a stored one (`PoolSupervisor.azureAccountBlock`) and the
spawn scripts exit 1. The manager's DuckLake initializer creates no chain secret (its init reads no
data file). Fleet nodes get no `AZURE_*` of the server's, so only an Azure VM's managed identity or
`cli` works there. AKS Workload Identity: `QOD_K8S_AZURE_WORKLOAD_IDENTITY` labels
`azure.workload.identity/use` only the node pods that sign through the chain
(`KubernetesQuackBackend.signsThroughChain`). When httpfs loads, qod-node resets the
GLOBAL settings httpfs copied from `AWS_*` / `DUCKDB_S3_*` to their defaults
(`ResetS3EnvironmentDefaults`), and when aws loads it sets `aws_default_credentials` false (its default
storage would sign any URL no secret matches with the instance's credential chain). Non-superusers may
not CREATE or DROP a SECRET (any storage, `connection` included), SET or RESET an `s3_*` or
`external_file_cache_*` setting nor any of `kReservedSettings` in `screen_rules.cpp` (secret
defaults, certificate verification, proxies, `extra_http_headers`, the HTTP client and connection
caching, credential refresh, `gcs_user_project`, etag checks, the caches), nor ATTACH (an attached
database keeps the keys it was opened with and serves every connection). For every principal, a remote
path (`az`, `azure`, `abfs`, `abfss`, `s3`, `s3a`, `s3n`, `r2`, `gs`, `gcs`, `http`, `https`) holding a
`.` or `..` segment is refused whatever reads it, a catalog's file list included: `remote_path_guard.cpp`
registers, right after the database opens, a file system DuckDB's virtual file system picks first for
such a path (`IsManuallySet`), whose every operation refuses it; secret scopes are string prefixes and a
store may resolve the segment after a secret was chosen. Disabling it by name (`disabled_filesystems`)
makes DuckDB refuse the path instead.

`allow_community_extensions`, `allow_unsigned_extensions` and `autoinstall_known_extensions` are
false on every node unless the operator sets `quack-on-demand.nodeExtensions.{allowCommunity,
allowUnsigned, autoinstallKnown}` (`QOD_NODE_ALLOW_COMMUNITY_EXTENSIONS`,
`QOD_NODE_ALLOW_UNSIGNED_EXTENSIONS`, `QOD_NODE_AUTOINSTALL_KNOWN_EXTENSIONS`; no Helm value: set them
in the chart's `env`), which reach qod-node as `--allow-community-extensions` etc. through the
non-secret spawn env on every backend and apply before the database opens, so init SQL cannot load
community or unsigned code either. Only superusers change them at runtime, and DuckDB refuses either
`allow_*` once the database runs. With autoinstall off, the spawn scripts `INSTALL httpfs` and
`INSTALL avro` before the tenant's initSql (an `extension_directory` or
`custom_extension_repository` a database's initSql sets does not apply to those two), and any other
statement that relied on autoinstall fails unless its extension is installed explicitly.

**Local files off (`QOD_NODE_ALLOW_LOCAL_FILES=false`, `quack-on-demand.nodeFiles.allowLocal`, default
`true`; no Helm value: set it in the chart's `env`).** Every launcher hands the variable to the spawn
script (local spawn env, Kubernetes pod env, the fleet assignment's `nodeFiles`, `qod fleet join`), and
only the exact value `false` makes the script end the init SQL, after every INSTALL, LOAD and ATTACH, the
federation SQL included, with `NodeFilesConfig.InitStatements` (written out in both scripts, pinned by
`NodeFilesScriptsSpec`, and fenced from the text above by two empty marker lines, so that a trusted text
that never closes a quote cannot swallow them): `LOAD httpfs`; `allowed_directories` set to the remote
schemes, azure's only where the init SQL loaded azure, since DuckDB stores a scheme with no file system
loaded as a local path; `allowed_paths` set to the five CA bundles httpfs looks for (`CaBundles`, re-check
the list at every DuckDB pin bump), since it reads them through DuckDB's file system and refuses every
HTTPS request when it may not ask; `enable_external_access` false. Then nothing on the node opens a local
path outside DuckDB's own temp directory and those five files, for anyone, a catalog's file list,
deletion schedule or Iceberg manifest included (`Permission Error: Cannot access file ...`), except
qod-node's own credential refresh (above): its private database, which no statement reaches, loads the
aws and httpfs extension files, and the AWS credential chain reads the AWS config and credentials files
and may start a `credential_process`, as it did for the init SQL. DuckDB
refuses SET or RESET of `enable_external_access`, `allowed_directories`, `allowed_paths` and
`temp_directory` while it runs. Spills keep working. It applies at each node's next start, and the health
probe checks it: with `false` it also reads `current_setting('enable_external_access')` on each node, as
the system principal (`QuackHttpAdapter.healthProbe`, `QuackBackend.allowsLocalFiles`), and only an answer
of exactly `false` passes. Anything else, a failed read included, holds the node out of routing like a node
that runs the canary (`ProbeVerdict.LocalFilesNotOff`, `NodeLoad.localFilesNotOff`, which a statement's
success does not clear): it is unhealthy, a statement answers as for no routable node, one ERROR line says
so, and the pool's `statusDetail` names the node and the setting and says to restart it or to upgrade its
image or fleet server (`status` does not move, as node health is not what it says). So an older node image
or `qod fleet join`, a node started before the setting and a switch statement that failed at init all
show. The probe has no threshold, so neither has this: a read that fails holds the node for one tick, and
the next read answering `false` lets it go. Reconcile goes by whether the process lives, so it never
restarts such a node: it stays as it is until someone restarts it, with no loop on a server whose release
will never apply the setting. With `true` the probe sends nothing more. A row whose resolved data path is
local (or a DuckLake or duckdb-file row with none) is blocked (`PoolSupervisor.localFilesBlock`, read from
the row, so on every replica), a `memory` row naming a local path included, though no node opens that path
(it is only the scope of the row's object-store secret): reconcile starts none of its
pools, no maintenance or merge node starts, no DuckLake init runs, `startupProblems` and the banner list
it, `/api/pool/list` says `blocked` with `statusDetail`. A create or an update that would make one, on a
derived path too (a tenant admin naming a path reads `403 superuser_required` first), and a pool create,
scale-up, resume or node restart of one,
answer `400 local_files_off`; a statement that would wake a suspended pool of one is refused at once, Flight
`INVALID_ARGUMENT`, naming the setting and no path (`FlightSqlRouter.CannotWakeLocalFilesOff`, no wait for
`resumeHoldTimeoutSec`); a manifest still imports one, and it is then blocked, so a backup always restores. `QOD_TENANT_FILES_ROOT` set with it refuses boot (`BootPreflight.checkNodeFiles`); the shipped
default data path is not judged, only rows and creates. The costs: what the init SQL did not load stays
out, `INSTALL` and `LOAD` being refused to superusers too, so of the extensions only `icu`, `json`,
`parquet` (built in) and `httpfs` always work, `ducklake` and `postgres` on a DuckLake node, `iceberg` and
`avro` where an Iceberg source loaded them, anything else only through a database's or pool's initSql;
`duckdb_extensions()` reads a `Permission Error`; a federated source that failed at a node's start no
longer heals on its own, nor does one added to a running node attach (`IcebergAttachVerifier`'s re-attach
starts with INSTALL, and a late Postgres ATTACH is refused anyway): restart the node; a `ca_cert_file` at a
path of its own is refused, so a private CA goes in the system bundle; views over local files (`qod serve
<local file>`, whose `memory` row names no path, so it is not blocked) start and refuse every read.
Residuals: it covers local files only and says nothing about what the node's own keys reach on object
storage. DuckDB leaves the temp directory allowed: a superuser reads and writes it, a non-superuser is
refused by the location rules, and a file list naming a file there reads it, which holds only spill files
(no Parquet: they read as nothing) and what a superuser put there; a superuser's init SQL that moves
`temp_directory` moves that allowance to the node's own `qod-spill.*` leaf under it (see "Spill folders"
in the qod-node section), and a tenant admin's cannot (it is not on the initSql allowlist). The five CA files stay open to DuckDB, for reading and for writing: a superuser's statement
reads them, and writes them as far as the node's OS user may, and a deletion schedule naming one of them
removes it when the node's OS user may (root; the node images run as uid 1000). A local file a superuser's
init SQL attached before the switch stays reachable (DuckDB adds attached paths to `allowed_paths`). A
superuser's `enable_logging` with file storage at a local path aborts the node (DuckDB's log writer throws
past the switch), and reconcile starts it again. A node is out of routing until this replica's probe has
read it (`not_checked`), so no statement reaches it first, but no probe visits a maintenance or merge node. Windows has not run it: `.ps1` is pinned by its dry run only.

**Tenant initSql runs under an allowlist.** `initSqlTrusted` on `qodstate_tenant_db` and
`qodstate_pool` (Liquibase `0053`, read-only on responses) records who wrote the text: a superuser,
the manager (`qod serve` boot provisioning, manifest import, a branch copying its parent) or an empty
text is trusted; a tenant admin's is not (`InitSqlTrust`). Trust rides the secret file's name
(`tenantDbInitSqlTrusted` / `tenantPoolInitSqlTrusted` vs `tenantDbInitSql` / `tenantPoolInitSql`);
the spawn scripts wrap an untrusted text between `-- qod:untrusted-begin <nonce> <label>` and
`-- qod:untrusted-end <nonce>`, and qod-node (`init_policy.cpp`) runs such a section statement by
statement, each parsed by DuckDB and run only when it is one `SET` / `RESET` (default or GLOBAL scope,
one literal) of the 15 names in `native/qod-node/init-settings.txt`, a read-only `PRAGMA` with literal
arguments, or `INSTALL` / `LOAD` by bare name of the 21 in `init-extensions.txt` (no `FORCE`, `FROM`,
`VERSION`, path or URL); anything else is skipped and logged by position, never by text. A database's
initSql runs before the catalog ATTACH, a pool's after it and before the federation SQL. Writes
(`database/create|update`, `pool/create`, `POST /api/pool/setInitSql` / `qod pool set-init-sql` / MCP
`set_pool_init_sql`) check a tenant admin's changed text with `qod-node --check-init` (SQL on stdin,
nothing run) and refuse `400 init_sql_refused` naming each statement's position and reason; where the
manager has no local qod-node (Kubernetes, fleet without `QOD_FLEET_EPHEMERAL=local`) the write is
accepted unchecked with `initSqlWarning`. A tenant admin's initSql holds at most 65536 bytes; the
`qod:untrusted-` marker text is refused in any initSql, every writer. A superuser re-saving an
unchanged text marks it trusted; boot WARNs per untrusted row that loses statements
(`InitSqlTrustReport`).
Federation sources of type `sql` (free-form `setupSql`) are superuser-only to create or change (`403
superuser_required`; `setup_sql_trusted`, false for every sql row stored before `0053`,
boot WARN per such row), and every `{{secret.NAME}}` in a `sql` template must sit inside a plain
single-quoted literal (`SecretPlaceholderScan`, `400 invalid_federated_source` naming the
placeholder); a stored template's unquoted placeholder is substituted only for a plain-token value
next to no quote, `-`, `/`, `*`, `$` or letter, else that source's block is left out
with a WARN. Manifests carry `initSqlTrusted` and `setupSqlTrusted`. A source's stored secrets, an
`externalRef`'s included, go only where they were saved for, the rule `TenantSignInWrite` holds for a client
secret: on a source holding any, `FederatedSourceHandlers.createSource` refuses a writer who is not a superuser
another `connection` or `config` (`403 superuser_required`, nothing written, audited denied), compared by
`FederatedSourceRules.sameConfig` on the whole value as its type reads it, so a client sending the stored values
back changes nothing, and likewise a write that would leave a read-only one writable, judged on the row it would
leave (`changesUseOfSecrets`), whoever made the source, since secrets record no author; its other fields stay open,
as do a source holding none and a delete and recreate. Every true to false written logs a WARN.

**Read-only federated catalogs bind every principal (decision 24).** A federated source's `readOnly`
flag (once it holds a secret, only a superuser makes it writable) is enforced on the node, superusers and the system principal included: since the node never asks
the manager about a superuser's statement, the set travels in the signed handle (the handle's required
`readOnly`, the pool's aliases folded with `Locale.ROOT`, sorted; `ReadOnlyCatalogs` /
`FederatedReadOnlyCatalogs`, disabled sources included, the system principal's handles carry `[]`).
qod-node refuses, in `post_bind` and `pre_optimize`, before the verdict cache and any decide call, a
plan that writes into such a catalog, creates, drops or alters there, or ATTACHes or DETACHes it
(`ReadOnlyRefusal`: `QoD: catalog <alias> is read-only`, not retryable). A tenant-db the lookup cannot
find fails the statement rather than caching "none". A federated source write (create, update,
delete) applies on the next statement: the serving replica drops the read-only and attached-catalog
caches of the tenant-db's pools (`FederatedSourceCaches.sourcesChanged`) and sends `qod_topology`,
whose `restore()` drops every peer's (`PoolSupervisor.onRestore`); the 60 s per-pool TTL stays only as a
backstop. Typed sources (`iceberg_rest`, `postgres`, `mysql`) keep the engine-level `READ_ONLY`
ATTACH option too, which binds at node spawn only. Residuals under "Residuals" below.

**Authorization metrics (decision 26).** Per replica: `qod_authz_decisions_total{tenant, kind=plan|screen,
outcome=allow|refuse|unavailable, mode=qod|opa}` and the distribution
`qod_authz_decide_duration_ms{kind}` (milliseconds, buckets 0.5 to 5000; Prometheus exports its
`_bucket`, `_count`, `_sum` and `_max`), both recorded by `DecideRoute` (`AuthzInstruments`); dry runs,
and calls refused by authentication or as malformed, are not decisions. The bounded caches report
Micrometer's Caffeine meters (`cache_size`, `cache_gets_total{result=hit|miss}`,
`cache_evictions_total`, ...) under `cache` = `qod_minted_handles`, `qod_issued_handles`,
`qod_dry_run_results`, `qod_effective_sets` and `qod_opa_decisions` (the last only while
`QOD_OPA_CACHE_TTL_SEC` > 0), plus `qod_cache_capacity{cache}`, their configured bound
(`CacheMetrics`); these are per replica, so sum them across replicas. Each node answers
`system.main.qod_authz_stats()` (one row of BIGINT columns since node start: `plan_cache_hits`,
`plan_cache_misses`, `decide_calls`, `decide_unavailable`, `decide_refused`, `local_refusals`,
`screen_calls`, `verdict_cache_size`, `verdict_cache_evictions`, `credential_sets_size`,
`row_policy_refusals`, then `exchange_runs` and `exchange_partitions`, the distributed runs and
exchange partitions the node's exchange store holds as of the read, 0 once every run it took part in
is closed or expired (`ExchangeStore::Holding`); system
principal only, a superuser gets `QoD: function qod_authz_stats is superuser-only` and a tenant user
the parse screen's `QoD: table function qod_authz_stats is not available to non-superusers`). Every
replica's health probe reads it after the canary (`NodeAuthzStats`; a failed read keeps the node
healthy and logs at DEBUG), but only the HA leader exports `qod_node_authz_<counter>_total{tenant,
pool, node}` (the seven counters plus `verdict_cache_evictions`, from deltas, a lower value counting
as a node restart) and the gauges `qod_node_authz_verdict_cache_size`,
`qod_node_authz_credential_sets_size`, `qod_node_exchange_runs` and `qod_node_exchange_partitions`
(`NodeAuthzStats.SizeGauges`, `MetricsBindings`, `isLeader`; a single manager always
leads), on Prometheus scrapes only, after a node's first healthy probe tick. `screen_calls` includes
the manager's own statements (preludes, the probe's reads). `QOD_AUTHZ_HANDLE_CONTEXTS_MAX`
(`quack-on-demand.nodeAuthz.handleContextsMax`, default 200000, boot refuses below 1000) bounds the
session handle contexts and nonces a replica keeps, each for 360 s (`MintedHandles`,
`IssuedHandles`): about `QOD_AUTHZ_HANDLE_CONTEXTS_MAX / 360` tenant statements per second per
replica (about 555 at the default); past it statements fail with `QoD: authorization unavailable,
retry: authorization context expired; retry` (retryable), signalled by `cache_evictions_total{cache="qod_minted_handles"}`.
A distributed run ("Distributed queries" below) mints `4 + R + C + T` handles, R its receiving nodes,
C its claimed nodes and T its tasks, the final stage included: the caller's facts call (2, the pool's
USE prelude and the call) and its T tasks keep a context each, while the writer (2), the R opens and
the C closes are the system principal's, which keeps none. So one run counts as `2 + T` statements
against that rate (two producer stages on 3 nodes each, then the final stage: 2 + 7). A rising
`qod_node_authz_verdict_cache_evictions_total` means `QOD_AUTHZ_CACHE_ENTRIES` is too small.

**Open sessions follow the policy version.** A FlightSQL or native front door session resolves its
effective set again on its first statement after its tenant's policy version (or this replica's
policy generation) moved (`SessionGrants`): a revoke reaches it on its next statement, a re-grant
restores it without a reconnect, and a user disabled, deleted or without the pool is refused there
(a control-plane outage during that check is a retryable `UNAVAILABLE`). On the native door a refused
statement inside a client transaction ends that transaction ("transaction aborted: <reason>; ROLLBACK
to continue"), and only a lone ROLLBACK is admitted, under no grants. A native client transaction
whose pinned node leaves the pool is fenced the same way (`FlightSqlRouter.PinLostAnswer`).
Superuser sessions follow it too (only the system principal's grants stay fixed), and a tenant-less
row whose kind is not `admin` is refused at the handshake (`PoolSupervisor.authorizeHandshakeDetailed`),
so a superuser demoted, disabled or deleted is refused on its next statement.

**Accepted over-refusals** (owner rulings, CONTRACT Addendum 4 items 13-21, 24, 30-32a: changing one
needs the owner; never loosen a rule to fix one). For non-superusers: an unclassified name (a typo
included) reads "is not classified"; a superuser-made macro, or a catalog macro shadowing a built-in
name (inside a built-in macro's body too), is refused until classified or called as `system.main`; a
plain view or stored expression (generated column, default, CHECK, trigger) that calls a user macro, an
unclassified or (outside a secure view) superuser-class function, the `histogram(<table>, <column>)`
table macro, or a `query()` that is not a literal query, or views nested past 16, makes its view or
table unreadable or unwritable; secure views follow the definition and session rules above; DESCRIBE
`key` / table_info `pk` are NULL; for an OPA tenant's user with no read-covering QoD grant, DESCRIBE and
SHOW TABLES are empty and SUMMARIZE is refused (the listings follow QoD grants, which OPA does not narrow);
`*.*.*` never covers a federated catalog (grant it by its alias). It does cover DuckDB's
`memory` catalog on the memory database's own pool (never on another pool, where `memory` is
instance-wide) and a custom `catalogAlias` (CONTRACT item 34's gap closed with the gateway screens;
pinned by `AuthzEndToEndCases` "a memory database" and "a database with a custom catalog alias"), so a
`qod serve` user holding the default `qod_all_tables` reads a `.duckdb` file attached under its stem
(`sales`) and the loose-file views in `memory`.

**Residuals** (known, not holes to report): foldable constant arguments are evaluated during bind
before a refusal (no value reaches the client); `pg_sleep` / `sleep_ms` are allowed, in bind-time
slots too; SQL stored by others (view bodies, defaults) runs its bind-time slots as the reader; a
statement-text function in such a slot of stored SQL (a view body's `unnest(...)`, `range(...)` or
`json_each(...)` argument) holds no call in the plan, so the decider does not refuse it to a policy
holder (the gateway's `StatementTextScreen` catches only the client's own text; the signed
"holds policies" handle flag of the node-side enforcement work will close it); an
optimizer extension loaded after qod-node is not re-described; statements an extension runs on its own
untagged connections (DuckLake metadata, Iceberg commits) are admitted as node-internal; under the
FlightSQL prepare probe a computed location and a SUMMARIZE run twice, and a fresh FlightSQL query
costs two decisions (the GetFlightInfo schema probe is a plan of its own). Read-only federated catalogs
bind superusers only through what the node describes (decision 24): a superuser can still write
through a raw passthrough (`postgres_execute`, `postgres_query`, `mysql_*`, whose SQL argument the
node does not read), a maintenance function taking a catalog name, an ATTACH of the same source under
another alias, or CHECKPOINT / VACUUM; each is superuser-only, so no other principal reaches them. A
superuser's `SET GLOBAL` of a parser setting can make the gateway's policy screens read a policy
holder's statement differently from the node. A principal holding create on a schema may create a
plain view over a DuckLake metadata catalog (`__ducklake_metadata_*`): nothing is read at creation,
and every non-superuser read through it is refused ("... is DuckLake catalog metadata, which only
superusers reach"), because a plain view runs with its reader's rights (spec decision 4; owner
ruling C16). In an OPA dry run the plan never executes, but what happens while binding still does
(the parse screen's checks, a user's S3 credential fetch). A restore that cannot take every permit
of the versions lock within 5 s (`PoolSupervisor.RestoreLockWaitMs`) is skipped with a WARN and owed
to a later local mutation's end (see "HA mode"), NOTIFY or snapshot refresh, and each such wait
holds new local mutations on that replica back for up to 5 s (and, once the restore holds every
permit, until its snapshot and hooks finish); a slow `createTenantDb` (database creation and
DuckLake init run inside the mutation) still makes restores time out, the first timeout lifting that
hold until the writes admitted before it have ended (a restore timing out meanwhile keeps that
cutoff). A multi-statement submission binds each statement as it reaches it, under the one handle
sent before its PREPARE, so a statement that binds more than 60 s after the send is refused
`qod-node: this connection has no verified principal`, COMMIT included, for superusers too (a single
statement may run longer). The merge is not affected: it sends one PREPARE per statement. A
statement a tenant user writes can still be answered as a retryable outage, and so stay out of the
denial audit, in four ways: a decision slower than `QOD_AUTHZ_DECIDE_TIMEOUT_MS` (no node can tell
it from a slow replica); an OPA tenant's OPA failing or timing out on a large or slow input the
statement makes (`OpaAuthorizer.UnavailableMessage`); more tenant statements per second than
`QOD_AUTHZ_HANDLE_CONTEXTS_MAX / 360`, which evicts handle contexts so refusals read `authorization
context expired; retry` (`cache_evictions_total{cache="qod_minted_handles"}` shows it); and an
unexpected exception in the decider, which `DecideRoute` answers 503. A row predicate runs on every
row DuckDB reads, those it hides included; it evaluates under `TRY`, so one that raises (a cast, a
conversion) admits no row through that policy rather than answering an error that quotes the row.

Which binary: `QodNodeBinary` (`ondemand/runtime/`) resolves it once at boot for every manager that
starts nodes on its host (runtime local, or fleet with `QOD_FLEET_EPHEMERAL=local`) and refuses to
boot without one, naming both ways to one (`QOD_NODE_BIN`, or a jar bundling CI's binaries).
`QOD_NODE_BIN` wins (a local build; the Windows launchers' download), else the binary the jar bundles
for its platform, installed as `<root>/<sha12>/bin/qod-node` beside a `<root>/<sha12>/lib` link to the
libduckdb the manager loaded (the shipped build's only rpath is `../lib`). Either way it must answer `--build-info` with this build's node protocol
(`QOD_NODE_PROTOCOL` in native/qod-node/CMakeLists.txt = `QodNodeBinary.Protocol`) and DuckDB
release; `--build-info` also checks the libduckdb it loaded. `LocalQuackBackend` hands it to every
spawn as `QOD_NODE_BIN`. Where no manager starts the node, the same protocol check runs elsewhere:
`qod fleet join` refuses (exit 2) a qod-node whose marker names another protocol than its
`qod_node.NODE_PROTOCOL`, and the node image build fails on one other than its `ARG
QOD_NODE_PROTOCOL` (both pinned to `QOD_NODE_PROTOCOL`).

CI builds the binaries and git tracks none (libquackwire stays vendored): every workflow that builds
the jar, the qod wheel or an image (release.yml, snapshot.yml, quack-node-snapshot.yml, nightly.yml,
one-image.yml) calls qod-node.yml in its own run (`workflow_call`) and stages that run's Linux and
macOS artifacts with `scripts/release/stage-qod-node-binaries.sh`. It checks all three first
(`verify_qod_node_binaries`: this checkout's node protocol and DuckDB release, `exchange=true`, one
DuckDB source id, and for Linux the glibc floor of `scripts/release/glibc-floor.sh`, which CI's
manylinux_2_28 build holds) and places nothing when one is missing or fails; otherwise it installs
them, executable, at `native/qod-node/binaries/<platform>/qod-node` (linux-x86_64, linux-aarch64,
osx-aarch64: the jar, through build.sbt, and the node image; Intel Macs are not supported: `qod start`
/ `serve` / `fleet join`, `run-jar.sh` and `QuackNativeSupport.hostRefusal` refuse them, and an x86_64
Python or JVM under Rosetta, pointing to Docker or an arm64 runtime; `Main.onSupportedHost` asks it
before the demo's or the embedded control plane's Postgres starts, none being shipped for an Intel Mac,
and `bootCheck` asks it first) and
`cli/src/qod_cli/qod-node/<platform>/qod-node` (the qod wheel and sdist, through
`cli/pyproject.toml`'s `artifacts`, for `qod fleet join`; release.yml checks both carry all three),
both gitignored (`cli/tests/test_qod_node_bundle.py` checks git tracks none). A push to main runs
qod-node.yml only through snapshot.yml, the one caller whose run uploads the Windows binaries to the
snapshot pre-release. In a checkout, `scripts/dev/fetch-qod-node-binaries.sh` downloads with `gh` the
artifacts of a successful run of HEAD by qod-node.yml or a workflow calling it, else of the newest such
run whose commit has HEAD's qod-node inputs (qod-node.yml's `paths`, which `ReleaseGateScriptsSpec` pins equal
to the script's list), or of `QOD_NODE_CI_RUN`, and stages them the same way. It takes only push,
workflow_dispatch and schedule runs, and release.yml's only on a tag push (a dispatched release builds the tag
it is given, not the commit its run names); a `QOD_NODE_CI_RUN` naming another is refused. A branch that changes
those inputs has binaries once qod-node.yml ran on it. `QOD_VERSION=BUILD ./scripts/run-jar.sh`
builds and stages the host's binary alone with cmake (Arrow included). A jar built with nothing
staged bundles no qod-node, and its manager boots only with `QOD_NODE_BIN`.
Both natives build for macOS 11.0 (libduckdb's own minimum), set once in
`native/cmake/macos-deployment-target.cmake`, which qod-node's CMakeLists.txt includes. The qod-node gate
checks a macOS binary against it on any host (`qod_node_macos_floor_check`, which reads the load
commands itself), and `scripts/release/macos-floor.sh` holds libquackwire to it in its refresh script,
the macOS CI legs and the release gate (skipped off macOS).
Windows' static `qod-node.exe` is too large to bundle: release.yml publishes
`qod-node-windows-<arch>.exe` with each release (snapshot.yml's `qod-node-windows-assets` job refreshes the
snapshot's), and
`qod start` / `qod serve` / `run-jar.ps1` download the one of the jar's release. The Kubernetes node
image ships the staged Linux binary and libduckdb in `/opt/qod-node`, and no DuckDB CLI; the root
image installs the wheel's at `/opt/qod-node` and drops the jar's. Build and test
locally: `cmake -S native/qod-node -B native/qod-node/build -DQOD_NODE_TESTS=ON
-DDUCKDB_HOME=<.duckdb/2.0.0, with include/>`, then `DUCKDB_CLI=<release duckdb> ctest --test-dir
native/qod-node/build`; forked Scala tests use that build (build.sbt sets `QOD_NODE_BIN`).

### State storage (Postgres only)

The control plane lives in a dedicated Postgres database (`qod` by default) holding normalized `qodstate_*` tables managed by Liquibase: `qodstate_tenant`, `qodstate_tenant_db`, `qodstate_pool`, `qodstate_node` for the registry; `qodstate_user`, `qodstate_role`, `qodstate_role_permission`, `qodstate_group`, `qodstate_user_role`, `qodstate_user_group`, `qodstate_group_role`, `qodstate_pool_permission` for the RBAC graph; `qodstate_federated_source`, `qodstate_federated_secret` for federation. Each managed tenant-db (e.g. `tpch_tpch1`) is a **separate** Postgres database next to it, holding the DuckLake `__ducklake_*` catalog. The `qodstate_*` prefix keeps control-plane tables from colliding with DuckLake's `__ducklake_*` namespace inside any shared database.

**Built-in RBAC objects.** Every tenant carries four protected built-ins (`BuiltinRbac`): roles `qod_no_tables` / `qod_all_tables` (`*.*.* ALL`), groups `qod_no_pools` / `qod_all_pools` (tenant-wide pool grant, `pool_id NULL`), flagged `builtin` (Liquibase `0045`, which also renamed `qodstate_user.role` to `kind`). Seeded by `createTenantWithBuiltins`, the manifest importer, and the idempotent boot `BuiltinRbacBackfill`: it runs on every replica before `PoolSupervisor` loads its caches, one transaction per tenant with per-tenant failure isolation (a failing tenant is logged and skipped, never fatal to boot), renames a NON-built-in row already holding a built-in name to the first free `<name>_renamed` / `<name>_renamed_N`, and folds a pristine legacy `admin` role (exactly one `* * * ALL` permission, no column/row policy) into `qod_all_tables`, moving its user and group edges. Deleting or editing a built-in answers `409 builtin_protected` from the supervisor choke points; the `qod_` prefix is reserved (case-insensitive, `400 reserved_name`), and manifest export refuses (`400 reserved_name`) a user-made `qod_` row rather than emit an unreplayable manifest (export omits the built-ins themselves). Tenant-user creation (REST, CLI `--role` / `--group`, MCP, SQL `CREATE USER ... ROLES ... GROUPS ...`) requires `UserMemberships`: omitted lists default to the permissive built-ins (`qod_all_tables` + `qod_all_pools`, i.e. ALL on every table of every pool), empty lists are refused (`400 roles_required` / `groups_required`), unknown names `400 unknown_role` / `unknown_group`; superusers (sending either list is a 400), SCIM and manifest import are exempt. New tenants no longer get a legacy `admin` role. The seeded boot admin's account kind is `quack-on-demand.admin.kind` / `QOD_ADMIN_KIND` (formerly `QOD_ADMIN_ROLE`).

**What a database row may reach.** A DuckLake tenant-db's Postgres database is named `<tenant>_<suffix>`, and a new tenant's name holds letters and digits only and starts with a letter (`Names.normalizeTenantId`, in `PoolSupervisor.createTenant`, so REST, MCP, `qod serve`'s provisioning and a module's direct call all get it; the REST handler maps it to `400 invalid_id`; a manifest import writes through the store and keeps the name it brings), so the first `_` of a database name marks where the tenant's ends. `TenantDb.onDefaultServer` decides the rest: host and port against the default's, as text after normalizing ASCII case, one trailing dot, brackets and a port's leading zeros, never resolved (`127.0.0.1` is not `localhost`), and false for a stored `pgHost`, `pgPort`, `pgUser`, `dbName` or `schemaName` holding whitespace, as no connection string reads such a value as one value (`validateSafety` refuses whitespace in each on every write, and any of `? & = #` in `pgHost`, which no JDBC URL reads as one host). QoD's login goes only to QoD's server: `TenantDb.withDefaults`, the one fill, used by `effectiveMetastoreFor` and `createTenantDb`, copies the default `pgUser` and `pgPassword` onto no other row, whoever wrote it, so an old such row fails to connect; every other reader (the DuckLake initializer, the catalog reader, the branch cloner, the merge fence, maintenance and merge nodes, every launcher through `NodeMetastore`) takes its map from there; the spawn scripts have no password fallback; `NodePgAddress` reads a server the same way, host and port. `effectiveMetastoreFor` of an unknown tenant and database holds neither that login nor the default `dbName`. `database/create` and `database/update` answer `400 own_login_required` (`TenantDb.ownLoginError`, in the supervisor) to a DuckLake metastore on another server without both, judging the stored row's result, since `mergeSecretKeys` keeps a secret an update leaves out, and refuse a move of server with the stored password left out (`movedPasswordError`): sent again, or sent empty to remove it. No exception for a superuser. On QoD's server a create never adopts unless its caller says so: `PoolSupervisor.createTenantDb`'s `writerTrusted` has no default (`TenantDbHandlers` passes it for a superuser's scope, which `qod serve`'s provisioning is; a manifest import writes rows and adopts through the init); otherwise a name another tenant's row holds, or a database holding anything (`DbAdmin.holdsAnything`), is `409 database_name_taken`, touching nothing, and an empty one is reused (a crash between the create and the row write; a crash after the DuckLake init leaves `ducklake_*` tables, which then take a superuser). An update moving a row onto QoD's server meets the same rule. A row on another server gets no `CREATE DATABASE` and no `DROP DATABASE` on any server: `initBlocking`'s `createMissingDatabase` is false there (a missing catalog is `400 catalog_database_missing`, nothing written), the bash spawn script creates only on the manager's `createDatabase` stamp (`TenantDb.CreateDatabaseKey`, never a caller's key), a branch is `400 branch_own_server`, and `dropCatalogDatabase` logs what it leaves at ERROR, on `database/delete` and on a tenant delete alike. It drops `td.name` only, only for a DuckLake row, never the control-plane database. `database/update` refuses a changed `dbName` of a DuckLake row, `400 db_name_fixed` (`TenantDb.dbNameChangeError`), unless `TenantDbPatch.writerTrusted`, a superuser; the rule below answers such a writer first; a branch registers its own through `registerBranchTenantDb`. A module's direct `updateTenantDb` states `writerTrusted` or meets all of this. `catalogAlias` and `schemaName` stay free: they only name things inside the row's own catalog.

**What a caller is shown of QoD's Postgres.** `HandlerResolvers.metastoreFor` is the one place a metastore leaves in an answer (`PoolHandlers.respond`, `TenantDbHandlers.toResponse`, both with a required viewer, and through them MCP): no secret for anyone, and for a caller who is not a superuser `TenantDb.metastoreShownToTenant`, nothing the defaults filled in and, on QoD's own server, no `pgHost`, `pgPort` or `pgUser`, whoever stored them. A row on another server shows its own. Error text has one rule too, `TenantDb.textShownToTenant`, a fixed text in place of one naming that host or user in the forms a connection's error uses, or the port beside that host (a bare value is left, as a refusal can quote a name the caller sent, and a tenant's own source on the usual port keeps its text): a blocked pool's `statusDetail` (`poolBlockReasonForTenant`, the reason only, as a fix can print the row's metastore), a REST answer of 5xx or 409 past `apiKeyGuard` (`ManagerServer.withServerTextWithheld`, the original at ERROR) and an MCP tool's error REST would answer so (`McpToolArgs.bridge` marks it, `McpRoutes` reads the mark). Other 4xx text stays, as it quotes the caller's own request. A statement's error on the data plane relays the node's text and is not read by this rule. `PoolSupervisor.updateTenantDb` keeps what such a writer is not shown when they leave it out, and refuses them naming any of those keys on QoD's server in one fixed text (`TenantDb.unshownServerKeyError`), so no answer says whether a value is right.

**What only a superuser chooses for a database.** `TenantDb.superuserChoiceError` is the one check, for any writer that is not a superuser: `PoolSupervisor.createTenantDb` asks it unless `writerTrusted`, which has no default (a module states it; `TenantDbHandlers` passes the caller's scope, so REST and MCP alike, and `qod serve`'s provisioning, which is `SessionScope.Superuser`, passes), `TenantDbHandlers.createRefusal` asks it too, so that a refused write never reaches the initSql check that starts a process, and `PoolSupervisor.updateTenantDb` asks it first of all its checks unless `TenantDbPatch.writerTrusted`, on the row the update would leave; `403 superuser_required`, `SupervisorError.SuperuserChoice`, nothing written. A manifest import and a branch's registration write rows and do not come here. Nothing judges an existing row at boot. It decides which Postgres server a row uses: none of `TenantDb.ServerKeys` (`pgHost`, `pgPort`, `pgUser`, `pgPassword`, `dbName`) may be added, changed or removed on any row, the row's result compared with the stored one, since an update's map can drop a key. `dbName` stays free on a `duckdb-file` row, where it names a catalog in the file, and one equal to the row's own name reads as none, as `effectiveMetastoreFor` resolves it. A password is held or not, in any spelling, and one sent counts as a change whatever it says; `GET /api/database/metastore-defaults` is superuser-only and the console's forms offer none of these keys to anyone else (`ui/src/api/metastoreForm.ts` carries them back as stored on an edit). A database's Postgres server is trusted as far as its nodes are: whoever controls it reaches what those nodes reach. A superuser who names one accepts that; an existing such row keeps working and is not judged; the login rule, the no-fill, no create or drop on another server, the `dbName` rule and the whitespace guard above stay for superusers' rows and stored rows. It also decides where the data lies, as a path is signed only with the keys the row holds, or a superuser's: a create names no path, or a folder of a remote store, not a bucket's or a container's root and with no `.`, `..`, glob or escape in it (`namesRemoteFolder`), with own keys (`holdsOwnKeys`: the explicit `objectStore` keys `ObjectStoreSecret` reads, complete for the scheme, so never a fallback to `QOD_S3_*` or the instance's credential chain; a local path with keys does not count), and never `metastore.dataPath`; an `objectStore` goes only with such a path. An update leaves `metastore.dataPath` as it is, and takes a change to `objectStore` (a secret sent is a change whatever it says, never compared) only on a row holding complete own keys, which stay complete, and any other value of it only with the scheme's secret sent in the same request (a stored secret goes only with what it was saved with, as a tenant's client secret goes only to its issuer, `TenantSignInWrite`); any other row takes none, adding, changing and clearing alike, a managed-storage row and a branch of one included (`managedRow`: their `qodstate_managed_prefix` row, since those keys are QoD's and `holdsOwnKeys` would read them as the row's); a value left as stored is not judged. `holdsOwnKeys` checks presence, not that the keys work, so it decides what a tenant admin may choose for a path of their own, never for one QoD signs. A DuckLake create naming no path, from any caller, gets `PoolSupervisor.derivedDataPath`: `siblingDataPath` of the default data path under the composed name, the derivation a row with no path already had, stored on the row. No default, or a default that is a bucket's root, is `400 invalid_contract`; a place `DataFolders.overlap` finds at, under or above any of `dataPaths()`, by whole segments, is `409 data_path_taken`, naming no one. So is a path an untrusted writer names, against all the location rules deny (`PoolSupervisor.dataFolderDenySet`, which `Main` wires to `LiveLocationRules.dataFolders`: so a folder dropped within its ten minutes and a managed prefix within retention too; unreadable, the create fails).

The legacy `file` mode (single JSON blob) was dropped 2026-06-12 along with the `stateStorage` and `statePath` config keys -- `PostgresControlPlaneStore` is always wired. Connections come from a HikariCP pool (size 20 on the control-plane store, 10 on `UserStore`); `close()` on the trait is called from the manager's shutdown hook.

### Managed object storage (QoD-provisioned data paths)

A DuckLake database can be created with `managedStorage: true` (REST `database/create`, CLI `qod database create --managed-storage`, admin UI storage mode "Managed (QoD-provisioned)") instead of a caller-supplied `dataPath`/`objectStore`. The manager then resolves `dataPath = s3://<bucket>/<tenant>_<dbname>-<id8>/` (`ManagedPrefix` in `ondemand/storage/`, `id8` = first 8 chars of the tenant-db surrogate id, so recreating a deleted name lands on a fresh empty prefix) and fills the database's `objectStore` map from the `quack-on-demand.managedObjectStore` config block (`QOD_MANAGED_STORE_ENABLED / _ENDPOINT / _REGION / _BUCKET / _ACCESS_KEY_ID / _SECRET_ACCESS_KEY / _URL_STYLE / _RETAIN_DAYS / _PURGE_SWEEP_SEC`, disabled by default), so every downstream mechanism (node `CREATE SECRET`, `SecretKeys` redaction, spawn env, manifest export) applies unchanged. `managedStorage` is exclusive with `dataPath`/`objectStore`, requires `kind=ducklake`, and 400s naming the env when the block is off; `database/update` has no `managedStorage` field, so there is no BYO-to-managed migration.

**A caller who is not a superuser never reads the managed bucket.** `ManagedBucketMask` (`ondemand/storage/`, `PoolSupervisor.managedBucketMask`, a no-op with managed storage off) has two forms. `mask` (strict) rewrites only the managed bucket with its own endpoint: `s3://`, `s3a://`, `s3n://`, `r2://`, `gcs://`, `gs://<bucket>`, path style `<endpoint>/<bucket>` (scheme optional), virtual-hosted `<bucket>.<endpoint host>`, the AWS hosts counting as the endpoint only when the store is on AWS; it never rewrites a bare host or a path-style URL on another host, so a tenant's own store on the same provider reads as written. `maskError` (broad, error text only, which nobody re-saves) adds path style on any host, the endpoint alone (`host[:port]`, and the bare host of a `host:port` endpoint unless loopback; never `*.amazonaws.com` / `*.googleapis.com`), `arn:aws:s3:::<bucket>`, S3 XML `<BucketName>` / `<Resource>`, a quoted bucket, `/<bucket>/<managed prefix>`, URL-encoded URLs and `X-Amz-Credential`. Both check with a plain `contains` before any regex. Neither confirms a guess: both take `said`, what the caller wrote (its statement at `FlightSqlRouter.shownTo`, the PREPARE text at the front door, an MCP call's arguments, a REST request's target and body, `ManagerServer.requestText`), and leave a match whose whole token appears there, so the echo of a correct guess reads like a wrong one; the system's own text around it (a data file URL, the endpoint) is still masked. `maskBody` masks a JSON body's error fields (`ManagedBucketMask.ErrorKeys`: `error`, `message`, `statusDetail`, `reason`, `detail`, ...) broadly and every other value strictly, and leaves `CallerTextKeys` (`sql`, `initSql`: also `said` for the error fields beside them) and `ResultKeys` holding no object (`rows`, `values`: query results) as they are. The bucket matches whole, so `s3://<bucket>-x/` stays. `displayBucket` is `quack-on-demand.managedObjectStore.displayBucket` (`QOD_MANAGED_STORE_DISPLAY_BUCKET`, default `managed-storage`), an S3 bucket name other than `bucket` or the manager refuses to start. The mask hides the location; it does not keep a guessable bucket name secret from a tenant whose statements reach that bucket (the store's own answer differs), so operators who need that use a name and host with a random part. Superusers read the real values; everyone else (tenant admins, tenant users, staff, their PATs and MCP tokens) reads the display bucket: strict in `TenantDbHandlers.toResponse` (`dataPath`, `effectiveDataPath`, metastore values, an `initSql` a superuser or the manager wrote, `initSqlTrusted`; a tenant's reads as written; a managed row's `objectStore` comes back empty, `PoolSupervisor.isManagedRow`), `PoolHandlers.respond` (`metastore`, a trusted `initSql`; `statusDetail` broad) and `CatalogHandlers` (`folder`, `dataFiles[].path`); `ManagerServer.withManagedBucketMasked` on every guarded answer (`maskBody`, a 4xx/5xx broad throughout; HEAD, no or a non-textual Content-Type and `text/event-stream` left byte for byte; the charset kept); every MCP tool result (`maskBody`) and error (`maskError`) in `McpRoutes`; a SQL failure at `FlightSqlRouter.executeWith` and the admin dialect (`shownTo`, broad), and a node ERROR_RESPONSE the native Quack front door relays (`QuackFrontDoor.shownToSession`, broad). Writes: a tenant admin's `database/update` metastore, objectStore and initSql values and `pool/set-init-sql` text that equal how the stored value is shown keep the stored value (`TenantDbHandlers.shownWrittenBack`, `ManagedBucketMask.writtenBack`), and a value that newly names `s3://<displayBucket>` (on update or create) is refused `400 masked_location`. Query results are not masked; the node keeps the location out of them: qod-node (protocol 11) refuses to anyone but a superuser or the system principal a statement that uses a table scan's `filename` virtual column (each row's data file URL), decided after the whole plan is walked (`Walker::LocationReads`), so a reference from a correlated subquery, a LATERAL or an `unnest` counts; an UPDATE, DELETE or MERGE references it once as a DuckLake row id (`Walker::RowIds`: a DELETE's expressions, the projection under an UPDATE past the columns it writes, a MERGE's from `row_id_start`), which is allowed; any other reference is a read. A superuser's description carries it as `"virtual":["filename"]`, which `AuthzDecider.alwaysOnObject` also refuses. For anyone but a superuser every scan's profiling metrics lose the entries that name files (`Filename(s)`, any URL: `node_hooks.cpp` `HideScanLocations`, at post_bind and after the optimizers), so EXPLAIN ANALYZE runs without them. The other routes to a data path were superuser-only already: `__ducklake_metadata_*`, `ducklake_list_files`, `duckdb_secrets()`, `duckdb_databases()` (its tags carry `data_path`), `current_setting()`, `duckdb_settings()`.

Every managed create writes a tombstone row in `qodstate_managed_prefix` (Liquibase `0027`); `database/delete` stamps `deleted_at` + `purge_eligible_at` (`+retainDays`, or now with `purgeManagedData: true` / `--purge-managed-data`). `ManagedStoreWiring` (in `boot/`) sweeps due rows every `purgeSweepSec` (60s floor), HA-leader-gated inside `IO.defer`, listing and batch-deleting objects in bounded batches per prefix per tick and stamping `purged_at` when a listing comes back empty; the retained window doubles as the undrop window. The root bucket is created if missing by a boot probe that only ever WARNs. **The managed bucket must have versioning OFF**: on a versioned bucket deletes write delete markers, listings go empty, and the worker stamps a prefix purged while non-current versions keep billing.

### Encryption at rest (create-time, per tenant-db)

`TenantDb.encrypted` (Liquibase `0039`) turns on at-rest encryption for one database. It is
**create-time only in both directions, and so is the key**: neither engine can encrypt, decrypt or
re-key in place, so `database/update` refuses a changed *or emptied* `encryptionKey`, and
`ManifestImporter` refuses any change of the flag itself (the only path in the system that could
flip it, since the update DTO has no such field).

- `kind=ducklake`: `ENCRYPTED` rides every ATTACH. DuckLake mints a key per Parquet file into
  `ducklake_data_file.encryption_key`; QoD holds no key material. Repeating `ENCRYPTED` on a
  non-creating attach is legal, and an unencrypted catalog records `encrypted='false'` explicitly.
- `kind=duckdb-file`: `ENCRYPTION_KEY` from `metastore.encryptionKey`, minted by `EncryptionKeyGen`
  when the caller supplies none. In `TenantDb.SecretKeys`, so it never round-trips through any
  response.
- `kind=memory`: refused, nothing is at rest.

The catalog-creating ATTACH is [DuckLakeInitializer.scala](src/main/scala/ai/starlake/quack/ondemand/DuckLakeInitializer.scala),
and it is the site that decides a DuckLake catalog's encryption **permanently**. `guardEncryption`
compares `ducklake_metadata.encrypted` against the row and throws a typed
`EncryptionMismatchException` (blocking, like `DataPathMismatchException`) rather than letting
DuckLake's raw error repeat once per spawn forever. Both metadata keys are read in one statement:
the guard runs before the advisory lock, so a two-statement read could observe a concurrent
initializer mid-write and block a pool until manager restart.

**`INSTALL httpfs; LOAD httpfs;` is forced whenever encryption is on**, regardless of dataPath
scheme. Encryption needs OpenSSL, which httpfs provides; under mbedtls DuckDB 1.4.1+ silently
REFUSES WRITES to an encrypted database. `STORAGE_SQL` only loads httpfs for remote paths, so a
local encrypted file would otherwise come up read-only with no error.

Asymmetry worth knowing: DuckLake errors when attaching an unencrypted catalog WITH `ENCRYPTED`,
but attaching an encrypted catalog WITHOUT the flag silently succeeds, so `guardEncryption` is the
only thing catching an `encrypted=false` row on an encrypted catalog.

Surfaces: REST `database/create`, `qod database create --encrypted [--encryption-key]`, the MCP
admin tool, manifest round-trip, admin UI. `QOD_REQUIRE_ENCRYPTION` (`quack-on-demand.requireEncryption`,
default false) refuses an unencrypted create on **both** the REST and manifest-import paths. Branches
inherit `parent.encrypted`; `BranchCloner` copies `ducklake_metadata` wholesale so the clone is
already correct. An exported manifest redacts `encryptionKey`, so it cannot recreate an encrypted
`duckdb-file` database: deliberate, the key must not leave the control plane.

**Trust boundary:** encryption at rest moves the boundary to the control plane. Whoever can read the
control-plane Postgres can decrypt the data, for both kinds, and no design at this layer changes
that. Note an exported manifest still carries `pgPassword` verbatim, which for an encrypted DuckLake
database opens the catalog holding every per-file key. Design: docs/superpowers/specs/2026-09-21-encryption-at-rest-design.md.

### Branches (Epic 1, writable zero-copy clones)

A branch of a DuckLake tenant-db is a separate DuckLake catalog: `BranchCloner`
(`ondemand/branch/`) copies every `ducklake_*` table into a new Postgres database
under one REPEATABLE READ transaction, rewrites data/delete file paths to the
parent's absolute location and points `data_path` at a **sibling** prefix
`<parent>__br_<id8>/` (never nested: the parent's orphan sweep would delete it).
The clone is registered as a `qodstate_tenant_db` row with `branch_of` set and
metastore key `catalogAlias` = the parent's alias, so the branch's own pool
(`__br_<id8>`, one Dual node) attaches it under the parent's DuckDB name and
grants, policies and user SQL apply unchanged (`TenantDb.catalogAlias` is the one
helper every alias-derivation site goes through; the spawn scripts honour
`catalogAlias`). Rows live in `qodstate_branch` / `qodstate_branch_merge`
(Liquibase `0037`). `BranchService` owns the lifecycle: create -> propose ->
merge / discard / TTL expiry (`BranchWiring` sweep, leader-gated); the merge is described after this
paragraph. Change sets come from `BranchChanges` (pure, over `ducklake_snapshot_changes` verbs; flush
artifacts and compaction are not touches). `PinnedSetResolver` pins every live branch's fork
snapshot, and maintenance expires nothing at or after the oldest one (`expiryFloor`), since reading
main's changes needs consecutive snapshots; the maintenance scheduler skips branch rows;
`deleteTenantDb` refuses a parent with live branches. Targeting: FlightSQL header `branch=<name>`
(authorized against the named parent pool), MCP `branch` argument, `qod sql --branch`.
`TokenRestriction.branchOnly` (PAT `--branch-only`, column `branch_only`) refuses
WRITE/DDL on a non-branch pool in `routedExecutor`. Merge is REST/CLI only (no
MCP tool, `McpCoverageSpec` exclusion). See
docs/superpowers/specs/2026-09-20-branching-v1-design.md and 2026-11-01-branch-three-way-merge-design.md.

**Merge:** approver != proposer, on an ephemeral `__merge` node with the branch attached as `qod_branch`;
every table the branch modified merges cell by cell, matched by `rowid` (main's side is empty when only
the branch changed it), in three stages: Prepare once, then
Decide and Apply per attempt, `RowMergeRunner` and `RowMergeSql`, working tables in the node's
in-memory database; a statement with an empty rowid set is never sent, because a semi-join on an empty
table reads the whole table; Apply is DELETE, UPDATE, INSERT in that order, because an UPDATE costs the
table its statistics for the rest of the transaction. A conflict refuses the merge unless the proposal
names a winner, `--on-conflict main|branch`; `--key` catches rows both sides inserted; `--hold-writers`
on the merge holds other commits on the merged tables. A merge names the proposal it approves,
`proposalId` / `--proposal`, because proposing again replaces the open row: another one in its place is
`409 proposal_replaced`, and one that has merged is `409 already_merged`, naming the main snapshot and the
tag, which is what a retry after a lost answer reads, ahead of the live-branch lookup that would call the
branch gone or a new branch's. A branch's commit lands once: every look reads the message of every proposal of
the branch; the open one's settles, another's refuses propose and merge, `409 proposal_unsettled`. An
Apply is marked on the row before it goes, `error` with the timeout prefix, so a crash reads like a
timed-out send: the proposal stays open and the fence row stays. A stage that writes is a list of single
statements on one connection, `QuackHttpAdapter.sendAll`, each after a session handle of its own, because
a handle lives 60 s and the node checks it at each bind: a PREPARE holding several statements is refused
past 60 s, COMMIT included. A timed-out list sends nothing more and closes, rolling back: the timeout
marks it abandoned before it answers (`sendAll`'s `abandoned`), since `timeoutAndForget` answers before
its cancel reaches the list; a dead
manager's node runs the statement in flight and stops, so only a COMMIT already in flight can land, and
its connection keeps its transaction open on the parent's catalog until the node goes. Known residual,
not a hole to report: once a retry arms, a COMMIT still in flight is held to the retry's snapshot, so a
main commit between the first run's snapshot and its first catalog read has no check. The commit is located by its unique message,
tagged `merge-<branch>-<id8>`, then the branch is torn down; `MergeFence` holds that commit to the
validated main snapshot through a trigger on `ducklake_snapshot_changes` in the parent catalog DB,
schema `qod_merge_fence`, refusing unless every later snapshot is row data or maintenance on other
tables, because DuckLake's own conflict check misses main writes that land before the merge's first read
or into a table the merge drops.

**Discard and expiry** never run under a run of that branch: a propose or a merge holds the branch's own
lock (`BranchService.runLock`, inside the parent's `__merge`) from start to end, and `retire`, the only
path to `Discarded` or `Expired`, tries it around a fresh read of the row and the status writes, then tears
down with it released. Busy, a discard answers `409 branch_busy` and a sweep skips the branch. An open
proposal whose own commit is on main is never abandoned: a discard answers `409 proposal_unsettled` and a
sweep skips the branch with an ERROR, so it stays, holding back expiry on the parent, until a merge records
it; a look that cannot be read is `502 catalog_unavailable`, or a WARN and the next sweep. A propose past
the branch's TTL is `409 branch_expired`, for every principal, before any node and again under the locks,
leaving an open proposal as it is: since a sweep skips a branch a run holds, a loop of proposals would
otherwise keep it, and the expiry floor, past the TTL. A merge past the TTL stays allowed: it is an admin's,
it cannot loop, and it is how an unsettled proposal gets recorded.

**Who may branch:** any principal who may connect to one of the parent's pools, over REST and MCP, in the
tenant it belongs to (`BranchHandlers.gate`, the one gate of every endpoint; design 8.2). Own tenant only:
`s.profile.tenant` for a session, `p.user.tenant` for a PAT, because the handshake resolves a user name
per tenant; anything else is `403 tenant_forbidden`, a tenant that does not exist included. Then the
routed executor's own decision (`caller.authzRequest`, on the pools the token's `databases` and `pools`
axes allow): `403 no_pool_access` with no reason, also for a database that does not exist; `503
authz_unavailable` when it cannot be decided. A superuser or an admin of THE TENANT IN HAND passes without
a pool grant (`BranchHandlers.adminOf`); an admin of another tenant who is a plain member here is a plain
member here. So a `--drop-admin` PAT reaches these endpoints as the plain user it is. Merge is admin only
(`admin_required`), with no MCP tool. A non-admin proposes and discards only a branch they own (`403
not_owner`) and asks for a TTL from 1 up to the server's default when it has one (`400 invalid_ttl`, naming
it; absent takes the default even when that is no TTL, the operator's own choice): a branch with no TTL
stops snapshot expiry above its fork for the whole database. The owner's rule on who gets in, the numbers
and the names below go together: open one without the others and it leaks.

**What a non-admin is shown.** Decide compares as the system principal, so with a write grant and a mask
or a row policy, `hasConflicts` is an equality oracle on what main wrote since the fork, through a key or
an UPDATE of a cell main also changed. So a non-admin who may not count a table gets no `rowConflicts` for
it (`None`), never the flagged row an admin gets (an admin can lift their own mask), and a merge row shows
a non-admin no row numbers at all. A non-admin who may count sees the numbers: a policy holder's count is
refused on every table (`CatalogReachingCalls`), so such a viewer holds no policy. Names follow filtered
metadata: `BranchActor.sees` covers a table when the handshake's effective set, narrowed by the token,
covers it for reading (`RO`, `RW` or `ALL`, exactly what `SHOW TABLES` lists), the parent's catalog alias
being the session catalog (`BranchHandlers.seenBy`), so a DDL-only holder who alters a table on their own
branch reads it only through `otherTables`, as their `SHOW TABLES` hides it.
`changes`, a merge row's summary, conflicts and keys list what they see, with no raw `unsupported` verb;
`BranchChangesResponse.otherTables` counts the rest; `mergeable` is the whole branch's. Tables they do not
see are not counted as them. `diff` and `schema-diff` of such a table answer exactly as for no such table,
at the point where that is decided (the `hidden` argument of `CatalogPreviewHandlers.dataDiff` /
`schemaDiff`, which has no default: the catalog's own endpoints pass `NoneHidden`), and a key on one as for
a table not in the change set, so its columns cannot be probed. An OPA tenant's users see what their QoD
grants cover for reading, as with their `SHOW TABLES`, since OPA does not narrow the handshake's effective
set: nothing with no such grant, and every name on the default built-ins. Residuals, not holes to report: refusal text and a merge row's
`error` can name a table of the change set; `list` shows every branch's owner and name; a proposer sees
whether an admin's merge of their proposal was refused for row conflicts, one bit per merge an admin runs;
and `threeWay` and a visible table's conflict reason tell a policy holder that main touched a table they
cannot fully read, one bit per table, not testable per guess.

### Pool suspend/resume (scale-to-zero)

`qodstate_pool.suspended` marks a pool scaled to zero WITH its role
distribution kept (unlike `stopPool`, which zeroes it, and `disabled`, the
never-auto-woken kill switch). Reconcile skips suspended pools. Reconcile
also heals a crash mid-suspend by draining any still-live nodes of a
suspended pool. The FlightSQL edge wakes a suspended pool on the first
statement: `resumePool(key, "query")` then a bounded poll
(`resumeHoldTimeoutSec`, env `PROXY_RESUME_HOLD_TIMEOUT_SEC`, default 60s)
until a routable node appears, else a retryable "pool is resuming"
UNAVAILABLE. REST: `POST /api/pool/suspend`, `POST /api/pool/resume`,
`startSuspended` on create. SPI: `PoolSuspended` / `PoolResumed` events with
reason `rest | query | module | idle`. See
docs/superpowers/specs/2026-07-18-pool-suspend-resume-design.md.

**Idle hibernation (core, ported from the hosted module).** A leader-gated sweep
(`HibernationWiring` in `boot/`, config `quack-on-demand.hibernation`, envs
`QOD_HIBERNATE_ENABLED` / `QOD_HIBERNATE_SWEEP_SEC` / `QOD_HIBERNATE_IDLE_MIN`)
suspends a running pool once it has served no statements for its idle window,
with reason `idle`. Participation is per-pool opt-in via `Pool.idleTimeoutSec`
(0 = explicit opt-out, floor 5 min) unless `defaultIdleMinutes > 0` sets a
manager-wide default, so the sweep is inert on a fresh install, like autoscale
without a band. Signal: `PoolActivity` (in `route/`) records StatementExecuted
(router sink) and PoolResumed (supervisor sink) timestamps, flushed
GREATEST-upsert by every replica to `qodstate_pool_activity` (Liquibase `0035`);
the decision core (`ondemand/hibernate/Hibernation.candidates`) is pure, with a
leader-local first-seen baseline so never-queried pools hibernate too. With
`enabled=false` Main does not wire `PoolActivity.sink` at all (the sweep's flush
is its sole drainer, same invariant as `PoolLoadStats`).

### Demand scale-out (owner-declared band)

Pools with `minNodes`/`maxNodes` set (create-time or `POST /api/pool/setAutoscale`)
gain readers under sustained load and shed them when quiet, never leaving the
band; writers are never touched and scale-in stops at `minNodes` (zero stays
hibernation's job). Load signal: StatementExecuted -> per-pool 1-minute buckets
(`PoolLoadStats`) flushed upsert-add by every replica to `qodstate_pool_load`;
the HA leader decides (`Autoscale.decide`, pure) and acts through
`PoolSupervisor.scale(reason = "autoscale")`, so quota gating applies. Config
under `quack-on-demand.autoscale` (env `QOD_AUTOSCALE_*`); `enabled` (default
true, env `QOD_AUTOSCALE_ENABLED`) is the manager-wide kill switch and the sweep
is inert without a band anyway. `minNodes == maxNodes` is a legal band that holds
the pool at exactly that size (the per-pool way to opt out). With the switch off
Main does not wire `PoolLoadStats` into the router's event sink at all, since the
sweep is that sink's sole drainer. Manual scale outside the band is refused
(`outside_band`).
See docs/superpowers/specs/2026-08-11-demand-scale-out-policy-design.md.

### Distributed queries (the engine)

A lone SELECT over a pool's DuckLake catalog may run on several idle nodes of the pool as a stage
graph, on a pool whose split is on (`POST /api/pool/setSplit`, off by default) while `QOD_SPLIT_ENABLED`
holds (default true; every replica must agree). Every node of the pool that may read must serve the
exchange (`exchange=true`, Linux and macOS builds), else every statement runs on one node with
`no_exchange`: a Windows pool never distributes. Config: the `split` block (`QOD_SPLIT_*`: the gate,
the rule and the cooldown) and the `engine` block (`QOD_ENGINE_*`: the planner's stages, workers,
broadcast and partition sizes, and `QOD_ENGINE_RUN_TIMEOUT_SEC`).
`QOD_ENGINE_EXCHANGE_COMPRESSION` (`lz4` by default, `zstd` or `none`) compresses exchange streams; a
profile's exchange carries `wireBytes`, the bytes on the wire, beside `bytes`. `wireBytes` is summed
over every stream: a partition sent to several nodes counts once per node, so `wireBytes` can exceed
`bytes`. A join may move its other side into the cut ranges of a range-cut side (`range` exchange),
and the planner prices a broadcast against a small table's whole read in every task. A grouping-sets
aggregate (ROLLUP, CUBE, GROUPING SETS: `Search.rolledUp`) runs whole over one task's rows or over rows
every task holds, or, when its calls decompose, is split at its finest grouping, each task's partial
gathered into one final task that makes the sets; it is never hashed, as a coarser set needs every
task's rows, and the stage writer refuses a whole one over rows a stage's tasks split. Design:
docs/superpowers/specs/2026-12-03-distributed-select-engine-design.md.

**The decision** (`split.SplitDecider`, before any node is claimed). The gate: a lone SELECT outside a
transaction, at least 2 idle nodes that may read, the caller running no other distributed query
(`SplitCallers`, else `caller_busy`), tables of the pool's catalog sized from `ducklake_table_stats`,
the largest over `QOD_SPLIT_MIN_BYTES`, and the rate times their size reaching `QOD_SPLIT_MIN_SECONDS`.
Then the facts call on the router's pick (the coordinator) as the caller (`QuackHttpAdapter.factsCall`),
read by `split.engine.PlanFacts`: text past 16 MiB (`MaxTextBytes`, the FlightSQL edge's default
message limit) is `facts_too_large`, never parsed; an answer it cannot read, text nesting past 64
levels included, is `facts_unreadable` (quiet: types compare as text, so an alias can
over-refuse), and facts deeper than 128 operators read as `plan_too_deep`. Then the planner in two
steps (`EnginePlanner.prepare`, then `finish`, each inside `TooDeep.orElse`, `plan_too_deep`) at the
catalog's current snapshot, on the idle nodes, with the pool's cost model, the key range read
between them ("Key ranges" below); facts holding a join past 256 conditions are `facts_too_large`,
and a catalog read that throws (`Leaves.measure`, `Leaves.narrowed`) is `plan_failed`. Then the
rule, in order: cooling down; a refusal of the planner's (`invalid_graph` is a manager bug, logged
at ERROR by code); a column a producer stage would send that the exchange cannot carry
(`exchange_type`: an ENUM, `split.engine.ExchangeTypes`, refused before the run since an ENUM reads
back as VARCHAR; a named ENUM type prints its name, so the node's `qod_exchange_send` refusal at the
task's bind is the backstop and reruns the statement on one node); a predicted one-node time under
`QOD_SPLIT_MIN_SECONDS`, or under the predicted distributed time times `QOD_SPLIT_MIN_GAIN`
(`not_worth_it`); then split. Two bounds, in ms (1 to 60000, refused at boot otherwise):
`QOD_SPLIT_GATE_TIMEOUT_MS` (`split.gateTimeoutMs`, default 50) bounds the gate's read of table
sizes not read in the last 10 s (`SplitCatalog.SizeSeconds`), which every lone SELECT of a split
pool may wait, those that never distribute included, so it stays small; `QOD_SPLIT_PLAN_TIMEOUT_MS`
(`split.planTimeoutMs`, default 500) bounds the facts call, the key range read and the planner
together, for statements past the gate only. Past either the statement runs on one node (`timeout`)
and its shape does not cool (owner ruling): its next statement is decided again, so a shape whose
decisions always time out pays up to the bounds on every statement.
`qod_split_decide_duration_ms{tenant, pool, outcome}` (`split` or `one_node`, buckets 1 ms to 60 s)
times the facts call, the key range read and the planner together, for statements past the gate only
(nothing for one the gate decided), so the bound can be set from what statements take. A DuckLake
cut column's type travels to the writer as DuckDB prints it (`SplitType`: `TIMESTAMP WITH TIME ZONE`
for DuckLake's `timestamptz`, the spelling the stage writer renders; it reads `TIMESTAMPTZ` too).

**The cost model** (`split.engine.CostModel`, `ExchangeRates`). A stage costs the bytes its busiest
node reads at the shape's rate (`secPerGib`) plus a fixed 0.25 s; an exchange moves each node's bytes
at the pool's learned rate: the median of the last 32 rates of producer tasks that sent at least
64 MiB, each its bytes over its duration, and 256 MiB/s until a pool has one. Rates are kept per
replica and per pool, in memory: a restart, or another replica, starts from 256 MiB/s. A shape's rate
is the median of its last 20 measured runs that read at least 64 MiB, a measured run being a one-node
run whose first answer waits for every row the node reads (`SplitDecider.pipelineBreaker`, which walks
the path the first answer comes up: an ORDER BY, a top-n, an aggregate, a DISTINCT, a window with a
partitioned or ordered call, a set operation other than UNION ALL; under a LIMIT, a DISTINCT or a
grouping with no aggregate call streams) (`ShapeStats`, per replica, loaded
from statement history at boot), else its pool's, else `QOD_SPLIT_DEFAULT_SEC_PER_GIB`.
`QOD_SPLIT_LEARN=false` (`quack-on-demand.split.learn`, default true) learns neither rate, from runs or
from history: every decision then reads the configured rate and 256 MiB/s. Groups DuckDB
does not know (owner ruling): DuckDB counts a key's distinct values only on its own tables, so over a
DuckLake table it estimates a GROUP BY at half its input rows (an expression) or all of them (a
column), and over any table when the key is an aggregate's result. An estimate of at least half the
input, the half rounded down, reads as unknown (`CostModel.groupsUnknown`): the partials are then
priced at their expected rows (`CostModel.partialRows`, the least expected cost of Chu, Halpern and
Seshadri, PODS 1999): the assumed bound, each task's partial at no more than its rows and
`CostModel.AssumedGroups` (100,000), plus `CostModel.UnknownGroupsWeight` (1%) of the gap up to the
most the input allows (DuckDB's estimate of the groups per task, at most the input's rows), and the
exchange, the final stage and the gather guard's planned bytes from that, so a plan that gathers the
partials into one task pays for the chance that the groups do not shrink; a lower estimate is used
as it is. No setting changes either constant. The risk: a
GROUP BY on a nearly unique key, an id over a large table, is distributed and shuffles every row,
which may take longer than one node would. A split grouping-sets aggregate is priced as a GROUP BY at
its finest grouping and its final's work over the sets is not, so a rollup over a nearly unique key
tuple (TPC-DS q67) gathers about every row into its one final task, which may take longer than one
node would. A cut whose every file holds NULLs saves nothing, so such a statement stays on one node
(`one_node_cheaper`).

**Key ranges** (`split.engine.KeyRanges`, `KeyRangeSql`, `Leaves.narrowed`). For each equality join
that restricts a large fact get (above `QOD_SPLIT_SMALL_TABLE_BYTES`, its key a plain unmasked
integral, decimal or date column that cuts well) to a small filtered dimension (its gets within
`QOD_ENGINE_DIMENSION_MAX_BYTES`, default 64 MiB, none row-filtered, at least one filter term),
along a path on which a fact row whose key matches no dimension row cannot reach the answer (inner
joins, the preserved side of a left or right join, the kept side of a semi, anti or mark join,
non-rolled aggregates; see `KeyRanges`' scaladoc), the planner asks the least and the greatest key
the dimension keeps: at most 8 asks, one `UNION ALL` read of at most 64 KiB, every table named
`AT (VERSION => N)` at the planner's snapshot, run by the decider on the coordinator as the system
principal (`QuackHttpAdapter.systemRows`) within half of what is left of `QOD_SPLIT_PLAN_TIMEOUT_MS`
and never more than half of it. The answer narrows the fact's files (`>= lo`, `<= hi` on the
column's statistics) before the search, the cuts are found again on what remains, and every read of
the fact in the stage graph carries `keep` (`col >= lo AND col <= hi`, `false` when the read found
no key), which qod-node's stage writer adds to every task. The decider skips the read when the
shape is cooling down or one node's predicted seconds are under `QOD_SPLIT_MIN_SECONDS`, as no range
changes that decision. A read that fails, is refused (logged at ERROR: the manager's own SQL refused,
or the node failed to run it) or times out plans the statement without ranges; so does a busy
catalog permit at the second step. A ranged plan the planner would refuse while the plan without
ranges splits answers the plan without ranges (`finish`: a range never makes a plan worse than
none), and a ranged `invalid_graph` is still logged at ERROR. A graph of fewer than two stages is
`one_node_cheaper` (`StageGraph.tooFewStages`, which the node refuses); a final stage that is not
last is `invalid_graph`. One node's predicted seconds and the bytes read stay
those of the statement's own reads of the whole fact (`Leaves.statementBytes`), which favours
splitting a narrowed statement; the gather guard judges the narrowed bytes of the reads the chosen
plan runs (`EnginePlan.readBytes`: the gets it reaches, a chosen share's cover in place of the parts
it covers). The search prices exchanges and the work after a narrowed
read on DuckDB's estimates, which a range does not narrow, so a narrowed fact may be read whole by
one task rather than cut (TPC-DS q17's catalog_sales). The decider's read is pinned to the run's
snapshot, so a range holds every key the run's tasks meet. `0` turns the reads off.

**Shared scans** (qod-node's `shared_scans.cpp`, `split.engine.Sharing`). The facts call groups the
parts of a statement that read the same tables through the same joins and groupings, and differ only
in their predicates, their aggregate calls or the columns they read. The parts are plain aggregates
over inner joins, filters and projections, and those regions themselves. For each group it builds,
on a second planning of the statement, a covering part: the shared predicates, the OR of the others,
each part's calls under its own `FILTER`, and a count per part for grouped parts, whose groups no
row of the part reaches stay absent. Each part gets a compensation that reads the cover. A group is
offered only when everything a cover evaluates over rows a part never saw raises nothing
(`MayRaise`). An aggregate call itself is exempt, as its `FILTER` keeps the part's own rows; its
arguments, its `FILTER` and its `ORDER BY` keys are not, since DuckDB computes them over every row.
At most 8 groups are offered. A part that is a materialized CTE's definition is never grouped, since
it cannot be replaced, and a group is dropped when a later DuckDB pass narrows a compensation's
columns below its part's width. A cover's references read its columns by position, so a projection
over the cover keeps the order they had where it was built. A part's own columns can still move
after the shares are built (a pass that swaps a join's children moves the join's columns, each
keeping its binding), so each compensation is put in its part's final order, column by column
through their bindings, and a group whose part's final columns are not the ones recorded before
that pass is dropped. The planner adds shares greedily while one lowers the predicted time
(`Sharing.choose`, each round the share that lowers it most); no setting turns sharing off or
changes how shares are chosen. The
one-node baseline counts the statement's own reads only, while the gather guard judges the reads the
chosen plan runs (`EnginePlan.readBytes`). A chosen share's cover runs once, as a CTE definition in
a stage of its own, and its compensations read its answer; the stage graph names the shares a run
takes (`shared`). A refused shared plan falls back to the plan with no share, at the same key
ranges, before the key ranges' own fallback and before one node (`EnginePlanning.sharedRefusal`; a
shared `invalid_graph` is still logged at ERROR). The writer refuses a share the facts do not offer
(`bad stage graph: shared`). Sharing never crosses a statement, so never a principal, a snapshot or
a policy set. Each task applies the node's policies when it binds, the cover's scans included.

**Windows and full joins split by key** (`split.engine.Placement`, `Search`). A full join whose two
inputs are hashed alike on its plain equality pairs places its rows by each pair merged
(`HashKey.merges`): a matched row's two values are equal, and a row one side alone holds sits where
that side's value hashes, so every row sits where the first non-NULL of the pair hashes. A
projection column merging that pair (its facts' `merge`, in either order) carries the placement, so
a window, an aggregate or a distinct on it runs where the join ran. A merge alone covers nothing,
and a range placement under a full join is opaque; a `COALESCE` left inside an aggregate's key
expression is an expression key and plans as any expression key does. `PlanFacts.check` refuses a
`merge` naming other than two distinct columns before it, of its type, that its projection's child
outputs (`facts_unreadable`). An aggregate, a window, a distinct or an equality join also hashes on
each nonempty strict subset of its keys that another operator's partition keys come from, at most
`Search.MaxSubsets` (8) per operator, the larger first, each in its keys' order (Selinger et al.'s
interesting orders, as partitionings; Zhou, Larson and Chaiken, ICDE 2010). The operators that
prompt subsets are those that partition (`Search.partitionKeys`): an equality join on its pairs,
unless it only broadcasts or gathers (null-aware, or of no known type); a plain aggregate on its
groups, never a grouping-sets one; a window on its keys, or on the column keys all its calls share
when they partition differently; a distinct on its columns. An operator's keys come from every
column `Search.lineage` finds back through `from`, a compensation's copies, a merged column's two
columns and the plain pairs of inner joins, and a join's cast pair counts by its uncast side only,
the side a hash on the pair keeps together. A hash on a subset costs what the hash on all the keys
costs, so on equal cost the plan with fewer subset exchanges wins (`PNode.subsetMoves`), then the
distribution as before: a coarser partitioning, whose skew the cost model does not price, is chosen
only where it costs less. An aggregate offers its input hashed on such a subset and run whole, and
its partials hashed on it into the final: the writer (`CheckPartialAggregate`) accepts a partial
aggregate hashed on a nonempty subsequence of its groups, in their order, each as its group's type,
as each group's partials still meet in one task, where the final regroups them by every group.
Grouping-sets aggregates still gather their partials. A window whose calls partition differently
hashes on the column keys every call shares, and gathers when they share none. With the groups
unknown, an aggregate's partials are priced at their expected rows ("The cost model" above: the
assumed bound plus 1% (`CostModel.UnknownGroupsWeight`) of the gap up to the most the input allows),
so a plan that gathers them into one task pays for the chance that they do not shrink. The stage
graph stays format 3: a writer of an earlier build refuses a partial hashed on some of its groups
(`bad stage graph`), an error and never a wrong answer. The planner trace is a test tool:
`QOD_PLAN_TRACE=q51,q97 sbt "testOnly *TpcdsPlanTraceSpec"` writes `target/plan-trace/<query>.txt`
for each TPC-DS query it names (the alternatives each search priced, then the planner's answer),
planned from the recorded SF1000 facts as `TpcdsKeyRangesSpec` plans them; with no `QOD_PLAN_TRACE`
it cancels.

**The run** (`split.engine.EngineRunner`, its node calls `edge.quack.QuackEngineNodes`). In order:
the coordinator and idle nodes that exchange are claimed (`held`, which routing ignores; fewer than 2
is `nodes_busy`); the writer, `qod_plan_write(spec)` on the coordinator as the system principal after
the pool's USE, renders every task's statement (`split.engine.PlanWrite`; a refusal is `plan_drift`
or `plan_refused`, counted by code, and `bad_spec` / `bad_stage_graph`, the manager's bugs, are logged
at ERROR by code only); the snapshot is pinned (`SplitPinStore`, a 120 s lease renewed every 40 s),
until the run ends without an answer or its answer is closed, so the final stage and the rows it
streams read the run's snapshot;
every receiving node is opened as the system principal with `qod_exchange_open('<directive>')`
(`exchange_open_failed` when one refuses or fails, else `timeout` when one outlasts its bound); each
claimed node runs one producer task at a time as the
caller holding the task's stage directive (`NodePrincipal.forStage`, `NodeHandles` `stage`), a stage
starting once every producer of each exchange it reads answered, its directive counting each
partition it reads by sending node (`StageSender`, the sum of that node's tasks' answers, which the
node's `qod_input` holds each sender's rows to); each task runs once in a run, so no node sends a
partition the same rows twice; the final stage runs on the
coordinator through the door's own node call, so its bytes reach the client as the node wrote them;
every node is closed with `qod_exchange_close('<run>')` as the system principal on every end. Each
receiver's credential is minted under that node's key (`ExchangeTokens`, the format qod-node's
`exchange_tokens.hpp` reads). A run that ends before the answer's first byte reruns the statement on
one node (`engine_rerun`) under its reason (`task_failed`, `task_refused`, `exchange_incomplete`,
`exchange_send_failed`, `exchange_open_failed`, `plan_drift`, `timeout`, `run_timeout`,
`gather_overrun`, ...); the failures among them cool the shape down for `QOD_SPLIT_COOLDOWN_MIN`
(`SplitFeedback.CoolingReasons`, the one place cooling is decided). A refused task does not: it says
something about the caller. Nor does `timeout`, a call past its own bound (the writer's or an
open's, `max(planTimeoutMs, 10 s)`; an open that a node refused or failed reads
`exchange_open_failed`, which cools): owner ruling, load is not the shape's fault. `run_timeout`
does, and so does `gather_overrun`: a producer's answer that takes a gather closing a partial
aggregate (its producing stage's root in `OpMode.Partial`, so a split aggregate's partials) past the
most of 1 GiB, eight times the bytes the planner priced it at and a quarter of the bytes the chosen
plan reads (`GatherGuard`, over `EnginePlan.plannedBytes` and `EnginePlan.readBytes`, after key
ranges and shares) ends the run before the gather's one-task reader starts, with one WARN line
naming the run, the exchange, the bytes and the limit; a gather of a result its producer runs whole
is never judged. A
kill during the writer, the opens or the stages ends the run there. A kill or the run's limit while
the final stage runs has its node interrupt it:
the door's call sends a CANCEL_REQUEST on its own connection, again every 200 ms until the call ends
(`NodeInterrupt`, the `interrupt` of `FlightSqlRouter.NodeSend`, `EngineRunning.FinalStage`), and
the run ends through the node's answer, killed or `run_timeout`, an answer that arrived meanwhile
closed; one stopped before its send sends nothing. A task or final stage its node answers with
DuckDB's interrupt (`EngineReasons.interrupted`: its statement cancelled there, a send blocked on a peer
included, which plan 4 keeps an interrupt) ends the run as a kill does: never a failed task, never
run again, cooling nothing. A task's error is read on its prefix after DuckDB's `<type> Error: `
(`EngineReasons.ofTask`; plan 4's texts are plain, never DuckDB's JSON): every failed send reads
`QoD: exchange_send_failed: <node>: <reason>`, a receiver's refusal (`QoD: exchange stream refused:
...`, matched on that prefix only), a credential that expired and a peer that does not answer
alike. A node's exchange port is derived (its node port plus one), never proved, so a port that
serves nothing fails the sends to it (`exchange_send_failed`, a rerun on one node). A node that
stops gives its open streams 3 s, then they fail, so a restart mid-run reads as a failed task or
send within seconds; a peer that vanished fails them within about 50 s (gRPC keepalive); neither
waits for the run's expiry. Nothing of the writer's answer, a task's SQL or a node's error is logged or recorded.

**The time limit.** `QOD_ENGINE_RUN_TIMEOUT_SEC` (`quack-on-demand.engine.runTimeoutSec`, default
3600, refused at boot outside 1 to 86400) bounds a run from its start (before the writer), and every
directive and exchange credential it signs expires then. Past it before the answer's first byte
reaches the client (a final stage still running is interrupted on its node): `run_timeout`, then a
rerun on one node, and the shape cools, since its next run
would spend the same time before its rerun. After the first byte: the answer still open
is cut and the statement fails, never run again. Nodes check expiry against their own clocks, so at
86400 a node whose clock trails the manager's refuses the open (`exchange_open_failed`) and the
statement reruns on one node. Every credential's `expires` is the run's: it is also its send's
deadline on the node (plan 4: the time left before it, at least 5 s), so a credential minted to
expire sooner would cut streams short. A send blocked on a peer therefore fails when the run's limit
falls: a task's failed send within `EngineRunner.ExpiryMargin` (1 s) of the limit, and any task's or
the final stage's end past it, reads `run_timeout`.

**History and metrics.** A run's history row reads `run_mode` `engine` (answered, or killed) or
`engine_rerun`, its stage count (`fragments`, a column older than the engine), its tasks (node, mode
`stage` or `final`, duration, outcome `ok` / `failed` / `refused` / `cancelled`, never SQL) and its
compute time (`computeMs`, every task's duration, a rerun's included), which metering counts, and its
profile (`run_profile` JSONB, Liquibase `0067`, `split.engine.RunProfile`, format `v` 1): each stage's
operators labelled from the facts (projections left out) with DuckDB's estimates, its cuts, each
exchange's kind, keys and the bytes its producers sent, and every task's node, start offset, duration,
rows and bytes sent, outcome and cut range; no SQL and no row value but the cut bounds; at most 256 KiB
(ranges dropped first, then the tasks, counted in `tasksDropped`); left out of the audit sink's lines.
`GET /api/history/statements/{id}/run` (an admin, under the history list's tenant scope) and `GET
/api/profile/statements/{id}/run` (the caller's own rows, a profile route matched as a template on
whole segments, `ManagerServer.ProfileApiRoutes`) answer `{runMode, shapeShown, profile}`, the same 404
for a missing, another's or a one-node row (`HistoryHandlers.runOf`); `qod history run <id>` and `qod
profile statement-run <id>` print it. `GET /api/profile/statements` reads statement history (the
caller's user name within the tenants it sees, the admin list's rows), not the replica's ring. The
console's statement list (`StatementTable`, a pill from `ui/src/history/runPill.ts`) opens
`StatementDrawer`: the SQL as sent, or laid out by `sql-formatter` (DuckDB dialect) once its "show as
sent" box, checked by default, is cleared, and, for a run with a profile, the stage graph
(`RunGraph`, `graphLayout.ts`) and node timeline (`RunTimeline`, `timelineLayout.ts`), linked by
selection. Meters, per tenant and pool:
`qod_engine_runs_total{outcome=completed|rerun|failed}`, `qod_engine_stages`,
`qod_engine_tasks_total{outcome}`, `qod_engine_exchange_bytes`,
`qod_engine_stream_bytes_per_sec` (each producer task's stream to one partition that carried at least
one 4 MiB flow-control window: its bytes over the task's time, a lower bound of the stream's rate),
`qod_engine_writer_refusals_total{code}` (`EngineInstruments`), beside `qod_split_decisions_total`,
`qod_split_fallback_total{reason}` (the decider's reasons, `timeout` for either decision bound among
them, and the run's, `run_timeout` included), `qod_split_gain` and `qod_split_decide_duration_ms`
(`SplitInstruments`). **For a principal
holding column or row policies** (neither a superuser nor the system principal,

`EngineRun.shapeShown`): no stage count and no tasks in history, no `qod_engine_stages`, no
`qod_engine_tasks_total` and no `qod_engine_stream_bytes_per_sec`, because the planner measures
tables before any row predicate applies, so the stages, the tasks and their streams follow rows the
policies hide, and `/metrics` answers anyone; the run mode and the
compute time stay, for metering, and the console's line names the mode alone.

**Tests.** `EngineTpchE2ESpec` (workflow `engine e2e`, Linux; `QOD_ENGINE_TPCH_E2E=1` runs it
elsewhere) loads TPC-H at SF1 into DuckLake (`QOD_ENGINE_TPCH_SF` changes the scale), splits each of
the 22 queries on four nodes under forcing settings (`EngineTpchWorld.forced`, `learn = false`) and
compares it with one node's answer, for a user under a row policy and a mask too, then cuts every
stream (a relay in front of each node's exchange port, `ExchangeRelays`), freezes a worker past the
run's time and kills one mid-stage: each ends in `engine_rerun` with the right answer, and the
nodes' `exchange_runs` and `exchange_partitions` return to 0. `EngineDifferentialSpec` (qod-node.yml's
Linux leg) is the differential test, a gate before `distributed` is released. It generates its queries over
TPC-H and over `EventsData`, a data set unlike TPC's built by `stage_sql_diff_test --setup` (a key holding half
the rows, NULL keys, UUID and case-sensitive VARCHAR join keys, a `NOT IN` list holding a NULL), planned over two
layouts: files in key order with the hot key's real file bounds, and in arrival order, where no join key cuts.
`TpchLakePlanSpec` plans recorded DuckLake TPC-H facts and catalogs without nodes, on idle pools,
under the product's settings and the forcing ones, and pins each answer with the planner's predicted
times (`one_node_sec`, `split_sec`, `gain`): `TpchLake`'s layout at SF1 on four nodes
(`src/test/resources/engine/tpch-lake`, checked against a fresh recording by `TpchLakeRecordingSpec`)
and a user's SF1000 catalog in two schemas, `by_key` and `by_date` (`lineitem` and `orders` sorted by
their key or by their date), on the benchmark's eight nodes (`TpchLakePlans.BenchmarkNodes`) and on
four for comparison (`src/test/resources/engine/tpch-sf1000`, checked by `TpchSf1000RecordingSpec`
against the `pg_dump` file `QOD_SF1000_DUMP` names, restored into a fresh database whose data path is
moved to a missing folder, so no byte of data is read; the recording holds no path). On eight nodes
at SF1000 the product's settings distribute every TPC-H query but q14 in `by_date`
(`one_node_cheaper`: its month lies in 12 date-sorted files, so one node reads little, and a cut by
date leaves `part` to exchange whole; `TpchLakePlans.OneNodeAtSf1000`); on four they also keep q05,
q08, q09 and q11 on one node (`not_worth_it`). `scripts/dev/engine-benchmark.sh` runs the benchmark
(`EngineBenchmark`, opt-in), one CSV line per measured run: both times (one node's empty when not
compared), run mode and reason, stages, tasks, bytes read, and over the statement's runs the decision
time and the streams between nodes with their mean rate, read from `/metrics` before and after
(`qod_split_decide_duration_ms` and `qod_engine_stream_bytes_per_sec`, `_sum` and `_count`); it prints
each table's data files, each stream rate beside what one 4 MiB window allows per round trip, the
`plan_drift` count and the decisions' bases. Local mode (`EngineBenchmarkSpec`, `QOD_BENCH_ENGINE=1`):
a manager in-process over TPC-H in `TpchLake`'s layout at `QOD_BENCH_SF`, a split pool against a
one-node pool at emulated round trips; under the forcing settings it fails a TPC-H query not
distributed, under the product's a statement one node answers under `QOD_SPLIT_MIN_SECONDS` whose
split median exceeds one node's by more than 10 % and 25 ms. Remote mode (`EngineBenchmarkRemoteSpec`,
`engine-benchmark.sh remote`; `QOD_BENCH_URL`, one manager's REST address, and `QOD_BENCH_TOKEN`, a
tenant admin's personal access token): one pool of a running manager, each statement distributed, then
on one node with the pool's split off (`pool/setSplit`, turned back on whatever happens), each one-node
run held to `QOD_BENCH_ONE_NODE_BOUND_SEC` and killed past it, its statement then `not compared`, never
a pass; every compared answer must equal one node's, and `QOD_BENCH_EXPECT` judges the decisions
(`pinned`: the SF1000 pins of `QOD_BENCH_SCHEMA` on eight nodes, on a pool of eight, and no learned
rate; `distribute`; `report`: none). `QOD_BENCH_ONE_NODE=false` skips the one-node pass (the split
stays on, every statement is `not compared`, no answer is checked), and with it
`QOD_BENCH_ONE_NODE_BASELINE` names an earlier run's CSV whose one-node medians, at the run's scale
and schema (`EngineBenchmark.baseline`, columns by name), the summary and the CSV's `baseline_one_ms`
give instead; it is read before any query runs.
`EngineBenchmarkFleetSpec` (`QOD_BENCH_FLEET=1`) runs the remote mode on one machine: an SF 0.1 catalog
in both schemas on a local S3-compatible store (`weed`), dumped, restored and registered by a
superuser, served by a fleet pool of two `qod fleet join` nodes. The SF1000 runbook on cloud machines
is `scripts/dev/engine-benchmark.md`. Times depend on the host's load: the script records the machine
and its load average beside the CSV.

### HA mode (opt-in, Kubernetes or fleet)

`QOD_HA_ENABLED=true` (helm: `replicaCount > 1`) runs N active-active managers.
All replicas serve REST + FlightSQL; one holds a Postgres session advisory lock
(`HaCoordinator`) and runs the singleton duties (reconcile respawns, bootstrap,
`qod serve` provisioning, DuckLake init, revoked-jti purge). Each acquisition of the lock starts a
new leadership term (`HaCoordinator.leaderTerm`, this replica's own count of its wins). The lock
sessions (the coordinator's and each `PgPoolLocker` acquisition's) take every bound from
`LockSession` (`ondemand/ha/`, #407), all multiples of the HA tick `QOD_LEADER_RETRY_SEC` (1 to 60;
HA refuses to boot otherwise, as 0 left them unbounded), applied by `SET`, never the `options`
startup parameter, which some poolers refuse: pgjdbc's `socketTimeout`, `connectTimeout` and
`loginTimeout` of 3 ticks (a tick whose answer is lost demotes and reconnects); the session's own
`tcp_keepalives_idle` / `_interval` / `_count` and `tcp_user_timeout`, so Postgres ends a lost
replica's session, freeing its locks, 8 ticks after it last heard from it (Linux's defaults took
over two hours, or 15 minutes once a NOTIFY was in flight; a server that cannot set
`tcp_user_timeout`, off Linux, reads it as 0 and relies on the keepalives; behind a pooler they
apply to the pooler's own connection); and, on the coordinator's session only, a heartbeat deadline
the server enforces, `idle_session_timeout` of 8 ticks (PostgreSQL 14 or later: on an older server
the coordinator never connects and logs one ERROR, `LockSession.UnsupportedServer`). The
coordinator sends a statement every tick, so the server ends its session, and frees the leader lock
for a standby, 8 ticks after the last one reached it, whatever stopped them: a lost host, a proxy
that stalls while it keeps the connection open and answers the keepalives, a tick its NOTIFY
handlers hold (they run on the tick). The leader's lease ends two ticks before that deadline:
`leaderTerm` is None 6 ticks after the send of the last round trip that found the lock held,
whatever the tick is blocked on, and a round trip on the same session within those two ticks
resumes the same term. So a tick its handlers hold past about 5 ticks stops claiming the lead, and
past about 7 hands it over. A lock the server frees itself (a restart, a failover, a terminated
backend) goes to another replica at its next tick while the old leader learns of it at its own. A
pool lock's session sends nothing while its mutation runs, so its deadline is 0 (set explicitly,
whatever the server's default); its wait is a series of one-tick `lock_timeout` waits, so the socket
timeout never cuts a wait for another replica's long mutation. A holder that is up and reachable
keeps its pool lock, one cut off from Postgres loses it after 8 ticks while its mutation may still
run, and one behind a proxy that stalls keeps it until the stall ends. Every HA
replica serves before it runs the leader duties: it binds REST first (a fleet claim waits for a
heartbeat that only REST receives), and one whose boot tick already won the lock logs `ha: leading
at boot; leader duties run once REST is up`. `LeaderDutiesRunner` (`boot/`) runs the leader duties
once per term on the HA refresh loop: at once when the loop starts, and at once when the replica
wins the lock (`HaCoordinator`'s `onAcquired` signals a `LeaderWake` that ends the loop's wait; a
promotion during a run gets one more run right after it); each later tick
(`QOD_TOPOLOGY_REFRESH_SEC`) retries what the term has not completed. A run checks the term before
each step and stops at a term change with an INFO (`ha: term N ended while its leader duties ran;
the leader duty '<step>' and the ones after it did not start`), the DuckLake init pass likewise
between databases and again right before each init (after waiting for `tenantDbRowLock`), leaving that
database planned, with an INFO of its own; a step already running (a reconcile pass included) and a
periodic reconcile pass in flight finish, and the next term runs every step again. Periodic
reconcile waits for the prerequisites of the current term (bootstrap, a complete restore,
provisioning, `planDuckLakeInit`: `LeaderDuties.prerequisites`); a failing later step does not stop
it. Bootstrap and its restore mark run once per term: a retry tick resumes at the first prerequisite
that has not completed in the term, never one that did; once they completed, a failed later step
makes the next tick run every later step again. The restore prerequisite is met by any restore that
read the store after the term's bootstrap step, whatever ran it (`PoolSupervisor.restoreMark` /
`tryRestoreSince`), as bootstrap writes the store outside the versions lock, so a restore the
snapshot refresh completed after that mark meets it. `planDuckLakeInit` only lists the databases
whose init the term still owes; the inits run after the gate opens, one database at a time
(`runPlannedDuckLakeInit`), and reconcile holds back only the pools of the databases the pass has
not attempted yet (`reconcilePartition`, which reads the plan before the blocks; INFO `reconcile:
holding N pool(s) of tenant-db '<db>' until its DuckLake init has run`), releasing each database's
pools once an init of its row's current configuration was attempted, failed or timed out included.
The inits run one at a time, so a slow catalog holds back its own pools and those of every database
planned after it until its init ends. An init whose row changed while it ran records nothing (no
success, block, pending mark or failure): the database stays planned and held, and the pass attempts
its current row, as many times as the row changes, until an init of the current configuration has
run. The check of the row, the record of the outcome and the id's removal from the plan (or its move
to the end) are one step under `tenantDbRowLock`, the lock every change of a cached row takes, so no
row change lands between them; a record that throws leaves the id planned and the pass fails, to run
again on the next tick. The retry before each reconcile pass (`retryPendingDuckLakeInit`: lock
timeouts, failures whose delay has passed) holds its database's pools while it runs
(`retryingDuckLakeInit`, read by `reconcilePartition` with the plan), and a retry whose row changed
while it ran runs again at once with the current row, so its pools are released only once an init
of the current configuration has run; a row the init no longer serves (deleted, or blocked for a
local path) is not retried and its pending mark and failure go. The retry reads the reconcile loop's
gate before each attempt, again once it holds the database's attempt lock and again right before its
init and, closed, runs nothing and leaves any hold already placed (one this round placed just before
that last check included) and the pending mark or failure to the next tick it opens. Attempts for one database run one at a time (`initAttemptLocks`); a planned init
never waits for one: finding a retry running (one an earlier term started), it leaves the plan and
places a retry hold in one step under `tenantDbRowLock`, so a planned init never ends a retry's hold
while that retry runs, and the hold ends with the next retry init of the current row. Every
write to the plan and the holds goes through state methods that require `tenantDbRowLock`
(`replacePlan`, `dequeuePlanned`, `requeuePlanned`, `holdRetry`, `releaseRetry`; a removed row
drops its hold). The hold orders an init of a database's current configuration before the heal of
its pools; it is no guarantee against a row edited while a reconcile pass has already chosen the
pools it starts, nor against a row edited while no init of it runs. A row whose configuration changes
when no init of it runs (`updateTenantDb` runs none) is not initialized until the next term plans
it, unless it holds a pending mark, a failure whose delay has passed or an outstanding retry hold,
which the next retry before a reconcile pass runs with its current row. A catalog this process already initialized with the same input (`duckLakeInitializedAs`: the
effective metastore, the encryption flag, the server) and whose last init succeeded is not
initialized again in a later term; a new, changed, failed, timed-out or refused row is. That memory
is the process's: a catalog changed outside QoD while its row stays the same is initialized again
only after a restart. Discovery is a later step: reconcile lists each pool's live nodes itself
(`QuackBackend.liveNodeIds`, failing open) and takes node rows and their tokens from the store, so
it neither adopts through discovery nor starts a second node without it. With
`QOD_RECONCILE_INTERVAL_SEC=0` the term's only reconcile is the duty's, after the inits and
discovery, so a failing discovery holds it back until a later tick. The first tick of a term whose
prerequisites fail logs an ERROR with the cause (`ha: reconcile waits in term N: the leader duty
'<step>' ...`), as the default level shows nothing below it, each later one that line as a WARN,
every `LeaderDutiesRunner.StalledAfterTicks` (10, about 5 minutes at the default 30 s refresh)
consecutive failures in one term an ERROR (`ha: reconcile stalled in term N: ...`), and the tick
that completes them after failures an INFO (`ha: reconcile open in term N after K failed ticks
...`); a later duty that fails logs a WARN (`ha: the leader duty '<step>' failed in term N; retried
next tick`). Two per-replica gauges show the gate without the logs: `qod_ha_reconcile_waiting` (1
while this replica leads and its current term's prerequisites have not completed) and
`qod_ha_leader_term` (this replica's own term, 0 while it follows, 1 on a single manager; not
comparable across replicas). A single manager still runs the duties before it serves, and a step
that fails there fails its boot (its log line still reads `retried next tick`).
The demo bootstrap (`QOD_BOOTSTRAP_YAML`) is one of the duties, so it also runs on promotion; it
imports only inside `ControlPlaneStore.whenNoTenants`: a store that already holds a tenant is
skipped without a lock; an empty-looking one is checked again and imported in one transaction that
locks out tenant creation, so it never imports over tenants another replica creates meanwhile. That
lock waits at most `DemoBootstrapHook.LockTimeout` (5 s, `lock_timeout`); past it the duty fails and
the refresh tick logs it like any failed leader duty.
Pool mutations serialize across replicas via per-pool advisory locks (`PoolLocker`; a single non-HA
manager serializes them in-process through `PoolLocker.inProcess()`, so pool mutations are per-pool
serialized on every runtime); caches propagate via LISTEN/NOTIFY on `qod_topology` / `qod_rbac` /
`qod_revocation` with a periodic snapshot-refresh fallback (a federated source write sends
`qod_topology` too, and a tenant's SSO settings rebuild its `TenantOidcRegistry` authenticator on
every replica whose tenant mirror changed). A `restore()` waits up to 5 s for this replica's own
running mutations (the versions lock, `PoolSupervisor.RestoreLockWaitMs`) and is otherwise skipped
with a WARN and run later, never published unlocked. While it waits, new outermost local mutations
on that replica wait for it (writer preference; a nested mutation does not), so overlapping short
writes cannot starve it; a restore that times out suspends the preference until every outermost
mutation admitted before the first timeout has ended (or a restore gets every permit), so one long
mutation does not hold the other writes back. A restore that times out during the suspension keeps
that first cutoff, so a chain of long writes cannot keep the preference off; a long write admitted
during the suspension costs at most one more restore wait of held-back writes once the preference is
back. The 5 s bounds the restore's wait for the lock; once it holds every permit, held-back writes
also wait for its snapshot and hooks to finish. A skipped restore is owed: a mutation's end runs it
only when the lock is then free, else the last mutation holding a permit runs it when it ends.
Node health is per replica and kept with the process it was measured on (`NodeLoadTracker`'s entry holds a `RunningNode.Process`): a node reads as `not_checked`, unroutable, through `snapshot(node)` (what `PoolSupervisor.snapshot`, the pool listing and the metrics read) until this replica's probe has answered for the process it runs as: a node just started or adopted (every node while the manager starts), and one a peer restarted under the same id (another host, port or process). This is `NodeLoadTracker.Unchecked.OutOfRouting`, what `Main` builds; `Unchecked.Routed` routes a node no probe answered for and exists for specs that run no probe. `HealthProbe`'s first-check loop asks such a node every `HealthProbe.FirstCheckEvery` (250 ms) rather than at the next tick, and `FlightSqlRouter.resolveSnapshot` holds a statement while no node can take it and one that could awaits that check (`FlightSqlRouter.awaitsFirstCheck`), polling every `resumePollInterval` up to `resumeHoldTimeout`, then routes as before. The probe's write (`probed`, which carries the local-files hold too) replaces another process's health, a statement's (`served`, `lost`) never touch it, and the probe records an answer only while the pool still lists the process it asked, and only when no other process of that node was measured after that lookup (`probed`'s `listedAt`, a `NodeLoadTracker.mark()` the probe takes before it), so an answer that was out across a move cannot undo the new process's check; `probed` says whether it kept the answer, and a dropped one runs no `onHealthy` (the engine and authorization samples are also published only while the pool lists the process they came from and that process is the one the tracker measured last, `NodeLoadTracker.whileMeasured`, atomic with the probe's write of another process). A check asks whether its node is still listed once it holds its slot and sends nothing otherwise, so a backlog of moved nodes cannot spend the slots, and `pingFn` is built inside the supervised check, so one that throws is recorded and released like any failure. The hold waits whenever no checked node can take the statement under `Router.pick`'s own role and capacity rules (`Router.eligible`), every one at capacity included, and a node awaiting its check could; a statement `Router.pick` sends to a pin (a client transaction's node, which takes it at capacity too, or a usable soft pin) never waits. Load counters, holds, draining and an operator quarantine are kept across a move.
JWT revocations persist in `qodstate_revoked_jti`. Every replica signs sessions with the same secret
without any configuration: an unset `QOD_SESSION_JWT_SECRET` resolves to the one row in
`qodstate_boot_secret` (see "Session model"), so HA no longer refuses an empty one. HA with the
local backend is refused at config load. See
docs/superpowers/specs/2026-07-02-manager-ha-zero-downtime-design.md.

Managed DuckLake maintenance is split (issue #210): the leader enqueues runs and reaps dead ones
(`MaintenanceReaper`), every replica drains, and the leader claims only runs queued longer than
`QOD_MAINT_LEADER_GRACE_SEC` (0 = three `QOD_MAINT_TICK_SEC` ticks), so followers run maintenance
while they have room (`QOD_MAINT_MAX_CONCURRENT` is per replica) and the leader takes the rest. An
HA deployment running a single replica waits out the grace on every run. The executing replica
writes the run's `node_id` before starting its `__maint` node and bumps `heartbeat_at` every tick
(`MaintenanceLiveness`); a run silent for three ticks (at least 60 s,
`MaintenanceConfig.livenessTimeoutSec`) is failed and its node stopped by the leader, the stop owed
on the row (`node_stop_pending`, Liquibase `0058`) and retried each pass until it succeeds; one past
`QOD_MAINT_RUN_TIMEOUT_MIN` (default 240) from its start is failed and its node stopped by its own
replica. Neither is requeued. The reaper reaps nothing for that liveness timeout after its replica
becomes leader, and after a failed pass it probes the control plane each tick and reaps again only
that liveness timeout after the first probe that succeeds, so owners whose heartbeats went stale in
an outage write again first. Residual: with `QOD_FLEET_EPHEMERAL=local` a follower whose JVM dies on
a host that stays up leaves its node running until swept on that host. Maintenance metrics are
recorded where a run executes (a reaped run's on the leader): sum them across replicas.

### `qod serve` boot provisioning (`ServeProvisionHook`)

`qod serve` has the manager provision its tenant, database and pool, so it holds no credential
for it: it writes `serve-provision.json` (owner-only: the database body can carry object-store
credentials) in its data dir, `{"tenant","database","pool"}`, the bodies of
`POST /api/tenant/create`, `/api/database/create` and `/api/pool/create`, deletes any earlier
outcome, and passes the spec's absolute path as `QOD_SERVE_PROVISION` (read like
`QOD_BOOTSTRAP_YAML`: env, else a JVM system property; unset or blank does nothing).
`ServeProvisionHook` (`ondemand/bootstrap/`) runs in the leader duties (`LeaderDuties`, `boot/`)
after `restore()` and before the DuckLake init and `reconcile()`, so a new database is
initialized and its pool spawned in the same boot; a single manager runs it before the REST
server binds, an HA follower only once promoted. It calls the REST create functions
(`createTenantAs` / `createTenantDbAs` / `createPoolAs`, every check and quota included) as
`SessionScope.Superuser`, audited with the actor `system`. Add-only: an object that exists and
matches is left alone; one that differs is refused and never updated (a database whose kind,
`dataPath` or `initSql` differ, or a pool name already serving another database, each reason
naming the way out: `qod serve <target> --name <other>` / `--pool <other>`), and nothing is ever
deleted. It stops at the first refusal and writes `serve-provision.outcome.json` beside the
spec, atomically: `{"status":"ok","created":[...]}` or
`{"status":"failed","step":"spec|tenant|database|pool","reason":"..."}` (`spec`: the file could
not be read or decoded). A failure never stops the boot, and no log line, audit row or outcome carries a
body or a secret. The launcher waits for `/ready`, then for the outcome within
`--ready-timeout`, deletes the spec once it has the outcome, and prints its banner or the failed
step with its hand-run command (`finish by hand:`). Attach mode (a manager already running)
still provisions over REST, with the caller's own credential. `DemoBootstrapHook`
(`QOD_BOOTSTRAP_YAML`) is unrelated: its manifest import replaces rows wholesale and runs only on
an empty store.

### The demo on S3 (`qod serve --demo --s3` / `--s3-path`)

The manager reads S3 keys only from its environment, so the CLI settles everything (`demo_s3.py`) and
hands it to the jar as `QOD_S3_*` plus `QOD_DEMO_S3_PATH` and `QOD_DEMO_S3_LOCAL`, an internal contract
not documented for `docker run`. `DemoS3` is the jar's half. The path's last segment must be
`qod-demo-<8 hex>`, the only folder `DemoS3.deleteRun` can delete, and the default data path is
`<run folder>/data`, since a row with no path derives its folder by replacing the last segment
(`replaceLastSegment`): the run folder itself would put the data beside it. Whenever a path is set and
`QOD_DEMO_S3_LOCAL` is not `1`, every client listener binds `127.0.0.1`, as the demo's superuser logins
are public and the environment holds real keys. `QOD_DUCKLAKE_DATA_PATH` is deliberately ignored by the
demo. The local store is a pinned SeaweedFS (`launcher.WEED_VERSION`, a sha256 per asset in
`_WEED_ASSETS`, hashed again at each bump), on loopback, with random keys. `weed_command` must keep
`-ip`, `-ip.bind`, `-logdir` and the `=0` flags (else a LAN bind, fixed ports 8181 and 9101, and logs in
the system temp folder). It is stopped with a hard kill, as it can take many seconds to honor SIGTERM.
`sweep_orphan` removes a store whose `qod` died, and does nothing while the CLI named `owner` in
`store.json` lives. Temporary AWS credentials are refused, as `QOD_S3_*` has no session token.
`DemoS3Spec` needs a real `weed` (`QOD_DEMO_WEED_BIN` or PATH) and is cancelled without one.
`--s3` is refused before any download on a platform with no SeaweedFS build (Windows on ARM); with
`--demo` and no `--s3-path` the object-store flags are refused, not ignored; a half key pair given as
flags is refused. Two limits on deleting the run folder in the user's bucket: on Windows, Ctrl-C stops
the demo before it can delete the folder (`subprocess.call` terminates the jar about 0.25 s later), so
the user removes it by hand (the `--s3-path` help says so); and a `qod stop` run from another terminal
uses its usual 10 s `FORCE_AFTER`, where the demo's own Ctrl-C waits up to 90 s
(`demo.BUCKET_FORCE_AFTER`, unless `FORCE_AFTER` is set), so it can stop the demo mid-delete: give that
command `FORCE_AFTER=90`. After a Ctrl-C teardown, `_run_supervised` waits `FORCE_AFTER`
(`config.force_after_seconds`) for the manager to exit before killing it, as `perform_stop` returns once
the ports close while the JVM is still deleting the run folder.

### Edge config + catalog ([quack.edge.config](src/main/scala/ai/starlake/quack/edge/config/), [quack.edge.catalog](src/main/scala/ai/starlake/quack/edge/catalog/))

The auth/ACL/session config types and the DuckLake catalog resolver live under [quack.edge.config](src/main/scala/ai/starlake/quack/edge/config/) and [quack.edge.catalog](src/main/scala/ai/starlake/quack/edge/catalog/). The pureconfig `ProductHint`s in [Main.scala](src/main/scala/ai/starlake/quack/Main.scala) override the `derives ConfigReader` defaults to use camelCase (matching `application.conf`) instead of pureconfig's kebab-case.

### Grant matching (the node decider)

Table grants are matched in one place, the node decision pipeline: `AuthzDecider` (`edge/authz/`, behind `DecideRoute`) judges the objects of the plan qod-node bound against the session's cached **EffectiveSet** (closure of roles · groups · `qodstate_role_permission` rows reachable through them) through `GrantMatch` (`edge/sql/`). Superusers (`qodstate_user.tenant IS NULL` and kind `admin`) and the system principal are allowed by the node locally and never reach it; an OPA tenant's objects go to its OPA instead (below). There is no gateway validator and no switch to turn the check off: `PostgresAclValidator`, `OpaValidator`, `TenantRoutingValidator` and `StatementValidator.allowAll` were deleted in Phase D (decision 29).

The `EffectiveSet` is cached in `PoolSupervisor` (`qod_effective_sets`, at most 10000 entries) with a 60s TTL keyed by `(userId, jwtRoles.hashCode, jwtGroups.hashCode)`; every RBAC mutator (`createRole`, `addUserRole`, `grantPoolPermission`, etc.) calls `invalidateEffectiveCache()` so a freshly-granted role takes effect on the next statement without waiting on the TTL: a new handshake resolves it, and an open session resolves it again on its first statement after the policy version moved ("Open sessions follow the policy version" above).

**DML / DDL grants are enforced per-table.** The node describes every object a plan reads or writes with its access; `GrantMatch.verbCovers` maps the canonical grant verbs (`RO`/`RW`/`DDL`/`ALL`, see `RolePermission.ValidVerbs`) onto the collapsed `Read | Write | Ddl`. A role permission of `verb=ALL` covers anything; `verb=RW` covers `Read` and `Write` but not `Ddl`; `verb=RO` covers only `Read`. A wildcard catalog grant covers only the session's own catalogs (`GrantMatch.catalogMatch`), never a sibling tenant's. Trigger DDL is superuser-only (tenant admins included).

**Names compare as DuckDB binds them** (security review C1): DuckDB folds identifier case for ASCII
letters only, so `"Clés"` and `"clÉs"` are two tables of one schema and a CTE `"clÉs"` does not
shadow the table `"Clés"`. Every comparison of a name against what DuckDB resolves (grants in
`GrantMatch` and `AuthzDecider`, CTE scoping in `TableExtractor`, `TableRef`, the metadata filter's
schema checks, the protected-write guard's policy coverage through `PolicyCoverage`) goes through
`ai.starlake.sql.IdentifierFold`, never `toLowerCase` / `equalsIgnoreCase`, which fold every cased
letter and made a policy step read the table as the CTE and pass its masked columns raw. qod-node
matches the signed column and row policies against the bound scan with DuckDB's own comparison
(`StringUtil::CIEquals`, `column_policies.cpp`, `row_policies.cpp`). A broader policy match is not
safe either: it can displace a table's own deny or OR another table's row filter into its own (owner
ruling D21). When several column policies cover one column, the node lets a deny win, then one naming
the table over a wildcard one, and refuses two different masks left (`QoD: conflicting column
masks`). Boot prints one stderr `WARN:` line per stored
grant, column policy or row policy whose names hold a non-ASCII cased letter
(`NonAsciiPolicyNameReport`), as such a row matches only an object spelled with exactly those
letters. The OPA input carries names folded the same way.

**Masks, row predicates and result names.** Both are applied on the node, in the bound plan, never
by rewriting the caller's SQL (docs/node-column-security.md, docs/node-row-security.md): the manager
validates each policy, signs the effective set's column and row policies (`NodeColumnPolicy`,
`NodeRowPolicy`, identity tokens filled) into an immutable snapshot the handle names
(`NodePolicySnapshots`, served to the node from `POST /api/internal/authz/policies`, `PolicyRoute`),
and qod-node binds each mask (`column_policies.cpp`, `BindMask`) and each row predicate
(`row_policies.cpp`) on its own, against the scanned table only. Over every covered base scan the
plan is: raw scan, then the OR of the matching row predicates (each `TRY(CAST(<predicate> AS
BOOLEAN))`), then the masking projection (each mask under `TRY`, keeping the caller's binding and
column positions), then the caller's expressions, inside node-made secure-view boundaries. So row
predicates read raw values, the caller's expressions see masked ones, and the statement runs as the
client wrote it: DuckDB names its result columns after the caller's own text.
A new or updated mask may use only the forms of `MaskForms` (an allowlist, `TransformSqlValidator`),
each admitted because DuckDB 2.0.0 answers it, over a value of every type the column may have, with
a result, a binder error or an error that quotes no value (`MaskFormsEvidenceSpec` runs each over a
column of every type, `VARIANT` holding an object and `BIGNUM` past a DOUBLE included): constants,
the column, `||` / `concat`, `CAST` / `TRY_CAST` / `::` to `VARCHAR`, `hash`, a subscript or slice
of any allowed form whose indexes are integer or string constants (bounds and step integer
constants), `upper`, `lower`, `trim`, `ltrim`, `rtrim`, `left`, `right`, `substr`, `substring`,
`lpad`, `rpad` and `regexp_replace` with constant arguments over any allowed form (the bare column
included: owner ruling, text or a binder error on every type), `md5`, `sha1`, `sha256` and `length`
over text only,
`coalesce` / `CASE WHEN .. IS [NOT] NULL` with string constants beside text forms or one other form,
`nullif` with a string constant, DOUBLE arithmetic over `TRY_CAST(.. AS DOUBLE)`, `length` or
`hash` (`/` by a nonzero constant, `%` by a positive integer, `round`, `floor`, `ceil`, `+ - *`),
and `TRY_CAST(<x> AS <scalar type>)` (`MaskForms.TypedTargets`: the integers, `FLOAT`,
`DECIMAL(p, s)`, `BOOLEAN`, the dates and times, `INTERVAL`, `UUID`, `BLOB`) whose `<x>` is a form of
known type (a DOUBLE result, text, `length` / `hash`, a constant), never the bare column or a form of
unknown type, as a TRY_CAST of a `BIGNUM` to an integer type raised an internal error that
invalidates the database. qod-node applies a mask only when its result has exactly its column's
type (a bare `NULL` is cast), refusing every read of the column otherwise, so that cast is how a
mask over a column that is neither text nor DOUBLE is written; boot prints one stderr `WARN:` line
per stored mask whose type differs from its column's (`MaskTypeReport`: the column's DuckLake type
read from the catalog, mapped to DuckDB's, the mask bound as `TRY(<mask>)` over a NULL of it in a
private in-memory DuckDB with external access off; only masks the validator admits, policies naming
schema, table and column, scalar types).
Function names must be plain (no quotes, no qualifier, nothing but `name(args)`). Anything else is
refused naming the part (a fixed phrase or the function name), never the mask; the stored text and
the parser's reading of it (`PolicyExpressionAnalysis.parseStoredExpression`) are both checked. `md5`,
`sha1`, `sha256`, `length` or a number function over the bare column is refused: DuckDB casts the
column implicitly, and the cast of a `VARIANT` or `BIGNUM` value quotes it; so is a subscript whose
index is not a constant (DuckDB casts the index). The validator's denylist and subquery walk is
`PolicyAst.nodes`, so it sees every child (subscripts, lambda bodies, IN lists, CASE operands,
a call's ORDER BY or FILTER). A mask and a row predicate are both read whole (`WholeExpression`:
every token read, no comment, which takes in `//`, and no `#`), on create, update and manifest
import alike, and a stored one is validated again when it is signed to the node: a stored row
predicate the validator refuses is signed as a predicate that cannot bind (`NodeRowPolicy`, one
ERROR line naming the policy, never its text), so every read of a table it matches is refused and
nothing else; boot prints one stderr `WARN:` line per stored mask a create would refuse
(`StoredMaskReport`), naming the refused parts, never its text; such a mask is signed to the node as
a deny (`NodeColumnPolicy.ofEffective`), so its column is unreadable until it is rewritten.

### OPA authorization (per tenant)

`qodstate_tenant.acl_mode` (Liquibase `0044`, null = `QOD_ACL_MODE`, default `qod`) hands a tenant's data-access decisions to its own OPA server: pool access at handshake (gate 4 through `OpaPoolAccess`) and table and file access per statement, asked by the node decider (`AuthzDecider`, `OpaAuthorizer.decide`) on the objects DuckDB resolved, after the rules QoD always enforces: each access carries `kind`, `columns` and `via` (the outermost secure view it is read through), and `locations` lists the files already admitted, with the scope that admitted each (`OpaInput.decide`, `client.edge` `node`, never `statement.text`). The gateway sends OPA nothing per statement. QoD grant tables are ignored for that tenant; memberships are still sent as identity. Any mode other than exactly `qod` is OPA.
Fail closed: only a literal `result.allow == true` allows; `row_filter` / `masks` are rejected; an outage, timeout or >1 MiB body is `UNAVAILABLE`, never a permission error, and the client sees only `"OPA unreachable or returned an error (see the manager log)"` (`OpaAuthorizer.UnavailableMessage`, also the dry run's text for a non-superuser): the tenant admin picks the OPA URL, so the transport cause (host, port, status) goes to the manager's WARN log only, and `OpaClient.jdkPost` masks the bearer token in it. Superusers never reach OPA. Decisions cache for `QOD_OPA_CACHE_TTL_SEC` keyed on every input field; Rego changes never kill live sessions.
Config block `quack-flightsql.opa` (`QOD_ACL_MODE`, `QOD_OPA_URL`, `QOD_OPA_TIMEOUT_MS`, `QOD_OPA_CACHE_TTL_SEC`); per tenant via `POST /api/tenant/setAcl` / `qod tenant set-acl` (token write-only, redacted in manifests). Dry run `qod tenant opa-test` (`POST /api/tenant/opaTest`, `OpaDryRun`): the handshake form asks the `connect` rule from the manager; the statement form (`--sql`, decision 25) runs one statement through `FlightSqlRouter.dryRun` on a node of the pool, as the named tenant user, under a `DecidePurpose.DryRun` context (`"purpose":"dryRun"` in the signed context, so it never shares a cached verdict), records the decider's outcome and the exact OPA input by nonce (`DryRunResults`, 5 min) and refuses the plan, so it never executes; it reports that input. It never wakes a pool: no routable node is `409 pool_not_running`. Other answers: `400 opa_mode_required` (tenant on QoD grants), `400 single_statement_required`, `400 refused_before_opa` (the gateway's or the node's refusal, or a superuser / system principal: a dry run runs only for a tenant user), `400 nothing_to_authorize`, `503 authz_unavailable`. Known limitation: filtered metadata still follows QoD grants, which OPA does not narrow, so an OPA tenant's user with no read-covering QoD grant gets empty DESCRIBE and SHOW TABLES answers and a refused SUMMARIZE (the gateway's rewrites read those listings), while one on the default built-ins sees every name. The starter policy in examples/opa covers `columns`, `via` and `locations`.
Starter policy and operator guide: [examples/opa/](examples/opa/README.md). Design: docs/superpowers/specs/2026-10-01-opa-authorization-design.md.

### REST authZ - tenant scope on every RBAC endpoint

Every handler in `api/{User,Role,Group,Membership,PoolPermission}Handlers.scala` calls `TenantScopeCheck.{reject,rejectForResource,rejectForUser}` before mutating. Id-only endpoints (e.g. `POST /api/role/delete {id}`) resolve the owning tenant via 5 supervisor lookup helpers (`tenantForUser`, `tenantForRole`, `tenantForGroup`, `tenantForRolePermission`, `tenantForPoolPermission`) before applying the gate. Tenant-A admin sessions and PATs get `403 tenant_forbidden` on any tenant-B resource; superusers bypass. Every caller is a session or a PAT (the static API key is gone), and the scope resolver is total (`SessionScope.resolver`): no credential, or one that stopped resolving, is `NoAccess`, never trusted. Missing ids 404 (no cross-tenant existence leak via differential error codes). See `RbacTenantScopeSpec` for the 14 cases that pin the contract.

### Tenant sign-in

A management login takes its authority only from `qodstate_user` rows. In db mode a profile the DB authenticator produced is its own grant (`AuthHandlers.mintSessionFor` tests `authMethod == DatabaseAuthenticator.AuthMethod`): its `(tenant, role)` is the row whose password was verified (for a tenant password login an admin row, or a regular user's row as a profile-only session). Every other login only proves who the user is, and its grants are read from the rows of the realm it was verified in (`LoginRealm`, `ondemand/auth/`): the tenant SSO callback, every system login under `identitySource=oidc` (the DB authenticator's too), and a password login answered by the manager-wide Keycloak or Azure password grant, under either `identitySource`. The basic chain tries that grant after the DB authenticator, so with one enabled a db tenant's password form also accepts the IdP's passwords (any failed DB check falls through to it). The IdP's role claim and any tenant it carries are discarded; `UserStore.grantsForIdentity(realm, ...)` is asked with `LoginRealm.Tenant(t)` for a tenant login (the SSO callback, or a db tenant's password form) and `LoginRealm.System` without a tenant. The email fallback of that lookup is decided by the entry point (`mintSessionFor`'s `lookupEmail`, which has no default): a password login hands none, so it signs in as the QoD user of that tenant with the same user name as the IdP account, with that row's rights only, and the lookup never retries with the email, which is why the IdP's user names must be assigned by an admin, never self-chosen (the seeded superusers `admin@localhost.local` and `admin` are names an IdP realm must not hand out; this holds on the data plane too, where a `superuser=true` FlightSQL or front door handshake binds the superuser row a token's `preferred_username` names); the SSO callback hands the token's email only when the IdP marks it verified (`email_verified` true), else an address the account holder typed could name the superuser's row. The IdP authenticators (`OidcBearerAuthenticator`, `JwtBearerAuthenticator`, `ResourceOwnerPasswordAuthenticator`) name the user by the token's `preferred_username`, else its `email` claim, else its subject, and refuse a token naming none of them (the password grant never falls back to the typed name, a bearer is never named `unknown`), so a token without `preferred_username` is named by an address its holder may have typed. One shared rule, `IdentityNaming.userNameMayBindRow` (`edge/auth/`), lets a name that came from the email claim (the profile's claims carry no `preferred_username` and `email` equals the user name) bind a row only when `email_verified` is `"true"`, on every plane: `mintSessionFor` then binds nothing and answers `403 not_provisioned` with no lookup; `EdgeHandshake` (FlightSQL and the native Quack front door, so the password grant on a basic handshake, a manager-wide bearer and a tenant's bearer from `TenantOidcRegistry` alike) refuses the identity as `Unauthenticated` with `IdentityNaming.UnverifiedEmailRefusal` before the supervisor gate, so no row is looked up and no JWT role or group is resolved (it refuses a blank user name, `IdentityNaming.namesNoUser`, the same way, which `TenantSelector` would otherwise replace with the token's `sub`). The database authenticator's profile carries no `email` claim and is never refused. `ResourceOwnerPasswordAuthenticator` carries `preferred_username` and `email_verified` into the profile's claims for that rule (`sub` and its other claims are as before: the FlightSQL data plane and OPA inputs read them). So a token with an `email` claim, no `preferred_username` and no true `email_verified` is refused on every plane (a token with neither claim is named by `sub` and unaffected); the likeliest breaks are an operator's external JWT signer that names users by `email` (fix: mint `preferred_username` or `email_verified: true`) and Azure v1 access tokens, since Azure never sends `email_verified` (fix: v2 tokens, which carry `preferred_username`). The tenant realm matches rows of tenant `t` only (its email fallback too), never a superuser row or another tenant's, so such a session is never `superuser`; its minted profile names tenant `t` whatever `authMethod` it carries (an SSO profile's is the issuer host, which a tenant admin picks), so a PAT minted from it is owned by the tenant's row; and an identity with rows only in other tenants or only a superuser row gets `403 not_provisioned` (the SSO callback lands on `/ui/?error=not_provisioned`). An IdP `admin` claim makes nobody admin or superuser. Superusers sign in through the bare `/ui/` or a password login without a tenant (`LoginRealm.System`, unchanged). The SSO service is wired whatever `identitySource` says, so tenant SSO works under the default `db` too (0.10.1 answered `/api/auth/oidc/start` with `404 auth_mode_disabled` unless `identitySource=oidc`); `identitySource` only picks the bare `/ui/` login mode and how that login's grants resolve, and under `db` that login stays password-only even when `QOD_MGMT_OIDC_*` are set. A tenant's SSO also needs the tenant itself to sign in through its IdP: `oidcStart` and `oidcCallback` serve a tenant scope only when `ManagementAuthModeResolver.modeFor(Some(t))` is `Oidc` (else `400 oidc_not_configured`, or a redirect to `/ui/?error=oidc_not_configured` with nothing minted), so a tenant switched to `db` without clearing its auth config keeps no SSO. On a db-mode manager the tenant SSO redirect URI is built from `QOD_MGMT_PUBLIC_BASE_URL` (`http://localhost:<port>` when unset, and the boot warning for that is gated on `identitySource=oidc`, at WARN). REST and MCP statements follow the realm rule: `ExecCaller.superuserAdmissible` (a session's `scope.superuser`; for a PAT, whether its owner has no tenant) reaches `AuthzRequest.superuserAdmissible`, which has no default (nor does `PoolSupervisor.authorizeHandshake`'s), so a caller that is not a superuser never binds a superuser row; the flag grants nothing, and `ExecCaller.system` stays the only route to the synthetic superuser set. A tenant whose console sign-in is OIDC (`ManagementAuthModeResolver`: a non-`db` provider with `issuerUrl`, `clientId` and a secret) takes no password on `POST /api/auth/login`: `400 sso_required` (its message links `/ui/?tenant=<tenant id>`), before any password check, so no lockout counter moves; an unknown tenant, or one whose sign-in is incomplete, still authenticates first (`401 invalid_credentials`, `400 tenant_oidc_misconfigured`), and the FlightSQL and Quack data planes still take its users' passwords. `GET /api/auth/mode` trims and lowercases the tenant it is given, as tenant ids are lowercase slugs.

Tenant admins configure their own tenant's sign-in (`tenant/setAuth`, MCP `set_tenant_auth`, `qod tenant set-auth`, the UI's Auth Provider page); `TenantSignInWrite` holds every write rule. The client secret is a write-only value (`qodstate_tenant.auth_client_secret`, Liquibase `0048`; `clientSecret` on the request, `clientSecretSet` on responses, `***REDACTED***` in manifests, redacted in `Tenant.toString`; the CLI never takes it on argv: `--client-secret-stdin`, `--client-secret-prompt`, `--clear-client-secret`) bound to the issuer it was saved with, the `setTenantAcl` rule for the OPA token: a save that changes `issuerUrl` drops the stored value unless it supplies a new one, and drops a carried `clientSecretRef` unless a superuser makes it (a superuser may pair a reference with the new issuer in one write; a tenant admin's carried reference is dropped). A `clientSecretRef` resolves from the manager's own environment, so only a superuser may add or change one (anyone else gets `403 superuser_required` and nothing is written), as for a federation `externalRef`. One secret source per tenant: a supplied value replaces a reference, a reference a superuser adds or changes replaces the value, and a write that does both is `400 secret_conflict`; a whitespace-only value is `400 invalid_client_secret`, and a `clientSecret` key inside `authConfig` is refused (`400 invalid_auth_config`, on `tenant/create` too). The admin UI warns before a save that would drop the secret or leave an OIDC sign-in incomplete (`issuerUrl`, `clientId` and a secret source are all needed; until then only a superuser, through the system login, can open the tenant's console).

`0048` parked every reference stored before it under `clientSecretRefUnconfirmed`, which nothing reads (that tenant's sign-in is misconfigured: `GET /api/auth/mode` answers `tenant_oidc_misconfigured`, the SSO start `oidc_not_configured`, and its password login `400 tenant_oidc_misconfigured` once the password verifies), so after the upgrade every tenant whose sign-in used a reference stays misconfigured until a superuser restores it (its admins can store the secret themselves only with a PAT or a session they already hold). Under an HA rolling upgrade a 0.10.x replica still serving writes stores a tenant admin's reference without the superuser rule and the migration, which already ran, does not park it: finish the rollout before tenant admins edit sign-in settings, or review the references afterwards. Boot logs one ERROR line per parked tenant (`ParkedSecretRefs`): the tenant, the reference, a request to confirm that its `issuerUrl` is the tenant's own identity provider, and the restore command. The reference is shown only when it starts with a known prefix (`env:`, `aws-sm:`, `gcp-sm:`, `azure-kv:`, `vault:`) and goes into the command only when it is made of `[A-Za-z0-9_:./=-]` (else the command shows `clientSecretRef=...`, and the full value is in `qod --json tenant list`); any other parked value prints as `<not a secret reference, not shown>` and the line advises setting a secret source (the tenant's own client secret, or a reference) instead of restoring it. `TenantSignInWrite.settleParkedKey` is the one rule for the key, shared with the manifest import: a save keeps it only when it carries it unchanged, keeps `issuerUrl` and holds no secret source; any other save drops it (a secret value or a reference, a moved issuer, a key the request adds, changes or leaves out), whatever the client (REST, MCP, CLI, UI, manifest), which ends the error line while the sign-in stays misconfigured until a secret source is set. Manifests export `clientSecret` as `***REDACTED***`; import keeps the stored value only for the marker with an unchanged issuer (`TenantSignInWrite.issuerOf`), refuses the marker otherwise, a whitespace-only value (an empty string means no secret), a `clientSecret` key in `authConfig` and a secret together with a reference, and an absent `clientSecret` clears a stored one; a `clientSecretRef` imports as written, so an export taken before 0.11.0 re-activates its references without the parked review. `TenantOidcRegistry` (FlightSQL bearer validation) reads no secret: a tenant's public fields alone (`google`: `clientId`; `keycloak`: `baseUrl`, `realm`, `clientId`; `azure`: `tenantId`, `clientId`; `aws`: `region`, `userPoolId`, `clientId`) give it its own authenticator, so a tenant admin can turn it on, and its tokens must carry that client id as audience. Design: docs/superpowers/specs/2026-10-24-tenant-signin-isolation-design.md.

### SCIM 2.0 provisioning (`/api/scim/v2/{tenant}`)

`ScimEndpoints` / `ScimHandlers` (in `ondemand/api/`) serve RFC 7643/7644 Users and Groups
over the RBAC store for IdP connectors (Okta, Entra): CRUD, `eq` filters
(userName/externalId/displayName), pagination, PATCH (active toggle incl. Entra's string
booleans, member add/remove/replace), plus ServiceProviderConfig/ResourceTypes/Schemas.
Bodies are raw strings (SCIM clients send `application/scim+json`, and errors must be the
SCIM envelope, not `ErrorResponse`). Auth: a tenant-admin PAT (a session also works) as `Authorization: Bearer`,
accepted by `apiKeyGuard` for the `/api/scim/` prefix ONLY, alongside the usual
header/cookie; a tenant-scoped PAT reaches only its own tenant's base URL. Mapping: userName=username (immutable), active=enabled, primary
email=email (EmailPolicy applies), externalId=new `external_id` columns (Liquibase
`0036`, written only by SCIM). The superuser realm is invisible to SCIM; passwordless
creates get a random password (users sign in via tenant OIDC). SCIM routes are excluded
from CLI parity (`cli/tests/test_rest_parity.py`) as machine-to-machine. See `ScimSpec`.

### Session model - JWT in HttpOnly cookie

`SessionTokenStore` is a stateless JWT signer/verifier (HS256, secret from `manager.auth.management.sessionJwtSecret`). `mintWithScope` returns the compact JWT; `get` parses + verifies + reconstructs the `Session` from claims. Revocation: bounded in-process jti denylist (lost on restart; the documented trade-off for going stateless).

On the wire:
- `AuthHandlers.login` returns the JWT both in the JSON body (`LoginResponse.token`, for the CLI and scripts, which send it as `X-API-Key`) AND as `Set-Cookie: qod_session=<jwt>; HttpOnly; Secure; SameSite=Lax; Path=/api`.
- `ManagerServer.apiKeyGuard` admits a session or a live PAT and nothing else, on the `X-API-Key` header (CLI, scripts; the name is historical) OR the `qod_session` cookie (browser), plus `Authorization: Bearer` on `/api/scim/**`. `/mcp`, outside the guard, admits only a live PAT as `Authorization: Bearer` (sessions are refused there).
- UI does not stash a token in localStorage; fetch's same-origin credentials policy auto-attaches the cookie.

**Personal access tokens on FlightSQL.** `EdgeHandshake` takes a `qod_pat_` credential, as the Bearer (the Arrow JDBC driver's `token=`) or as the Basic password with the user `token` or the owner's name (`EdgeHandshake.patTokenOf`, `decidePat`), before the external bearer chain. It resolves through `PatAuthenticator.resolve` (unknown, revoked, expired, a disabled owner: `invalid, revoked or expired token`). Only a tenant user's token: a tenant-less owner, or the `superuser` header, is refused (`PatNotTenant`), since nothing on the node checks a superuser. The owner's tenant binds (a `tenant` header naming another is `TenantForbidden`), the `pool` header picks the pool, `databases` / `pools` are checked there, and the token's `TokenRestriction` rides `AuthzRequest.restriction`, so `roles`, `verbCeiling` and `branchOnly` attenuate the effective set and reach the node's decide step. `dropAdmin` is not enforced by the node (`DecideContext` only forwards it to OPA); it matters for the SQL admin dialect, which a token session never uses: `FlightProducerImpl` passes `adminDispatch = patId.isEmpty` on every `router.execute`, as REST and MCP pass `false` (`RoutedExecutor.viaRouter`), so a claimed admin statement (`CREATE USER`, `GRANT`, `UNDROP TABLE`, ...) goes to the node like any statement. `tools`, `maxRows` and `stmtTimeoutMs` are only the routed executor's, so a token carrying one is refused (`TokenRestriction.flightSqlRefusal`). The session records the token (`ConnectionContext.Entry.patId`), ends no later than its expiry, passes `patId` to every `router.execute` (history, audit, `killByPats`), and `ActiveStatementHandlers.killByPats`, which revocation runs here and over `qod_pat_kill`, drops it (`ConnectionContext.dropByPats`). The Quack front door builds its handshake without `patOf` and still refuses tokens. `qod sql` sends `QOD_TOKEN` as the password of `token` when no SQL password is set.

Cookie attributes are configurable: `sessionCookieSecure` (env `QOD_SESSION_COOKIE_SECURE`, default `true`), `sessionCookiePath` (env `QOD_SESSION_COOKIE_PATH`, default `/api` -- override behind a path-rewriting reverse proxy). The JWT exp is absolute (8h from mint by default, env `QOD_SESSION_IDLE_TTL_SEC`); there's no sliding-window refresh. The secret is resolved by `BootPreflight.withSessionSecret` (over `SessionSecretStore`, `ondemand/state/`) right after the Liquibase apply and before anything reads it: a non-empty (after trim) `QOD_SESSION_JWT_SECRET` wins, is used as given and is never written to the database; otherwise the first boot generates one and stores it in `qodstate_boot_secret` (Liquibase `0049`, row `session_jwt`; Postgres generates the value, 96 hex digits from three `gen_random_uuid()`, at least as strong as `SessionTokenStore.randomSecret()`, so it never travels as a bind parameter that statement logging would record), and every later boot and every HA replica reads it (`INSERT ... ON CONFLICT (name) DO NOTHING` then `SELECT`, so replicas booting together converge on one value). Sessions and password-reset links therefore survive restarts. While a value is configured the stored row is left untouched, so removing the env falls back to it. Boot prints one line naming the source (`from QOD_SESSION_JWT_SECRET (quack-on-demand.auth.management.sessionJwtSecret)`, `generated and stored in the control plane`, `stored in the control plane`), never the value (println, not the logger, so the default ERROR level can't swallow it); `/api/config` shows the configured key only as `(set)` / `(unset)`, and neither manifest export nor telemetry reads the table. Every consumer takes the resolved `mgrCfg`: `SessionTokenStore`, `ResetTokenStore`, the management `OidcStateCodec` and `SqlTokenOidcService`. Rotation: change `QOD_SESSION_JWT_SECRET`, or, for the stored one, `DELETE FROM qodstate_boot_secret WHERE name = 'session_jwt'` and restart every replica; either way every session and outstanding reset link dies. Set a value only when another service verifies the sessions: Starflow (`qod start --with-starflow` generates one into the profile, Compose's `SESSION_JWT_SECRET` feeds both `QOD_SESSION_JWT_SECRET` and the `JWT_SECRET_KEY` bearer provider). **Trust boundary (read is not write):** a writer of the control-plane database (the Postgres admin, or anyone holding the control-plane login, nodes that inherit it included) gains nothing new, since it can already rewrite `qodstate_user`. A read-only holder (a `pg_dump` backup, a snapshot, a read replica, a SELECT-only role) now also gets the management plane: on an install with no `QOD_SESSION_JWT_SECRET` it can forge a superuser session. That comes on top of the credentials the same database already stores, among them: each tenant-db's catalog `pgPassword` and duckdb-file `encryptionKey` (`qodstate_tenant_db.metastore_params`), its object-store keys (`object_store_params`), inline federation secrets (`qodstate_federated_secret.value`), the node-key secret (`qodstate_node_authz`), the manager's bearer to each node's `/quack` endpoint (`qodstate_node.token`), tenant OIDC client secrets (`qodstate_tenant.auth_client_secret`), tenant OPA tokens (`qodstate_tenant.opa_token`) and each user's own S3 keys (`qodstate_user_s3_credential.secret_access_key`, `session_token`). Protect control-plane backups and replicas like the secret itself; when they are less trusted than the manager, pin `QOD_SESSION_JWT_SECRET` from an external secret store: nothing is persisted then, and backups never carry it.

Forced password change: `qodstate_user.must_change_password` (set via `mustChangePassword`
on `user/create` / `user/update`) makes `DatabaseAuthenticator` refuse the password on BOTH
the REST login (401 `password_change_required`) and the FlightSQL handshake, until the user
swaps it through the public pre-session `POST /api/auth/change-password` (current password
is the credential; new must differ; clears the flag). The auth queries MUST project
`(password_hash, kind, enabled, must_change_password)` - a shorter custom
`QOD_AUTH_DB_SYSTEM_QUERY` / `QOD_AUTH_DB_TENANT_QUERY` fails boot and every login.

**Regular-user profile sessions.** The manager UI is not admin-exclusive: a tenant-scoped
`kind=user` principal can log in through their tenant (the blank/system login, by password or
system OIDC, serves only tenant-scoped admins, superusers and staff, and a tenant's OIDC SSO only
its admins). `AuthHandlers.mintSessionFor` accepts a DB-mode `Tenant(t)` login from any
principal holding a grant on `t`, not just an admin, and mints a non-admin, profile-only
session (`LoginResponse.admin = false`). `ManagerServer.apiKeyGuard` demotes such sessions (and
a non-admin's PATs) to a fixed allowlist (`isProfileApi`: `/api/auth/whoami`,
`/api/auth/logout`, `/api/profile/usage`, `/api/profile/statements`, `/api/profile/pools`,
`/api/profile/databases`, the caller's own `/api/auth/pat/{create,list,revoke,delete}`, their own S3 credentials
`/api/profile/s3/{list,add,remove}`, and `/api/auth/sso/ticket` when the
Starlake integration is on; `isBranchApi`: `POST /api/branch/{create,propose,discard}` and the `GET`s
`/api/branch/tenant/<t>/database/<d>/branches[/<b>[/changes|/diff|/schema-diff]]`, matched on method and
whole segments, never a prefix, which also skip the guard's URL-tenant check since `BranchHandlers.gate`
decides) and answers `403 admin_required` on everything else; the UI mounts
only Quick Connect (`/connect`, their landing) and the Profile sections for them.
`GET /api/profile/pools` (`qod profile pools`) answers
`{"pools":[{"tenant":...,"tenantDb":...,"pool":...,"status":...}]}` (the field names and
`status` values of `/api/pool/list`, `ready`, `disabled` or `blocked`, nothing else) for the pools of the
caller's tenants (every tenant for a superuser) that it may connect to, each decided by the
FlightSQL handshake's own `PoolSupervisor.authorizeHandshakeDetailed` for the request
`ExecCaller.authzRequest` builds, and narrowed by a PAT's `databases` / `pools`; a denied
pool is omitted, and an unavailable decision (the tenant's OPA unreachable) answers
`503 authz_unavailable`. Starflow lists pools through it with the user's own session (a
starlake-api change), so it holds no QoD credential of its own.
`GET /api/profile/databases` (`qod profile databases`) answers
`{"databases":[{"tenant":...,"tenantDb":...,"tableCount":...,"branchOf":...}]}`: the databases of
exactly the pools `/api/profile/pools` lists (`ProfileHandlers.connectable`, one decision for both),
each once, so a database the caller holds no pool grant on is never named; `tableCount` is the
database list's (`TenantDbHandlers.tableCountFor`, read only for the listed rows), `branchOf` the
parent's id on a branch (`TenantDbResponse` carries it too). It exists for Quick Connect, since a tenant
user cannot read `/api/database/list`.

**Quick Connect** (`/ui/connect`, `ui/src/pages/QuickConnect.tsx`, `ui/src/components/ConnectCard.tsx`,
pure helpers in `ui/src/connect/quickConnect.ts` and `ui/src/nav/quickConnectNav.ts`): the first
sidebar entry, above the module links, of a tenant admin and a tenant user (`QUICK_CONNECT_NAV`,
rules `notStaff` and `notSuperuser`), and their landing: the profile layout's catch-all and the
admin layout's bare `/` (with or without `?tenant=`) and unknown paths go there (`adminCatchAll`;
old bookmarks still map through `legacyRedirect`); a superuser keeps the dashboard and staff their
first page. One card: a database select (always shown; `name (N tables)`, `(1 table)`, `(no tables
yet)`, the bare name when the count is unknown or -1; branches hidden), read from
`/api/database/list` for a tenant admin and `/api/profile/databases` for anyone else; a pool select
of that database's pools from `/api/profile/pools` (a database change selects its first pool);
a Token select: New token (the default) or one of the caller's own PATs (`/api/auth/pat/list`)
that `usableTokens` keeps, neither revoked nor expired and not restricted away from the database or
the pool, newest first, `(read only)` after a `verbCeiling: 'RO'` one. An existing token's secret was
shown only once, so its setups carry `TOKEN_PLACEHOLDER` (`<YOUR_TOKEN>`) and a note saying to
replace it; its own ceiling drives the dbt read-only note. For a new token: a required Name, which
`tokenNameTaken` refuses when any listed token of the caller holds it (trimmed, case-insensitive,
dead ones included, since the Access tokens page lists them until deleted; the check is the UI's
alone, the server accepts duplicates), and
Read only (default, `verbCeiling: 'RO'`) or Read and write; Create token mints one PAT scoped to
the database under that name, expiring in 90 days, `dropAdmin: true`, then adds it to the page's
list (`createdEntry`) without reading the list again and clears the name. Changing the database,
the access or the token pick hides the new token; changing the pool only updates the setups
(`ConnectTabs` with a fixed `pool`, and the dbt read-only note), and drops a pick the new pool
does not allow. A "Manage
access tokens" link opens Profile > Access tokens.

### Account lockout, SMTP, and self-service password reset

`qodstate_user` carries an optional `email` column (Liquibase `0029-user-email`). A row with an email can use the public self-service reset flow and is eligible for lockout; a row with a non-email username and no email cannot reset by email and is never subject to lockout.

When the username itself is in email format, `email` is auto-set to it and immutable - `user/create` / `user/update`, manifest import, AND boot seeding (`BootPreflight.seedAdminUsers` derives `email = username` for an email-format admin, matching the 0031 backfill so fresh and upgraded installs agree) all follow the rule; a conflicting value is rejected with `400 invalid_email`; pre-existing rows are backfilled by Liquibase `0031-user-email-from-username`. This means the default seeded admin `admin@localhost.local` carries `email = admin@localhost.local`, so it IS lockable when lockout is on and reset-eligible. A locked or forgotten superuser password is recovered with `qod admin reset-password` (writes the new hash straight into the control-plane database and clears `failed_attempts` / `locked_at`, for every configured admin name or the one `--username` names; it re-enables a disabled superuser only when `--username` names it, which also revives that account's personal access tokens, while a reset without `--username` leaves a disabled account disabled and says so; works with the manager down against an external control plane; it never starts Postgres, so for the `qod serve` embedded one that Postgres must be running and a stopped one is refused), or by another superuser through `qod user update --password`; a deleted superuser row comes back at the next boot with `QOD_ADMIN_PASSWORD` set (`BootPreflight.seedAdminUsers` creates any configured admin whose row is missing). A restart does NOT reset it: the admin is seeded only when its row is missing, and `QOD_ADMIN_PASSWORD` is used on that first boot only (`qod start` / `qod serve` prompt for it then and never store it). With the default `QOD_ADMIN_USERNAME` (`admin@localhost.local,admin`) both superusers share that first-boot password: rotate each one (`qod auth change-password --username <name>` per name); `qod admin reset-password` resets every configured admin name by default (`--username` targets one). Because `admin@localhost.local` is not a routable mailbox, its self-service email reset does not deliver by default - set `QOD_ADMIN_USERNAME` to a real address for email self-recovery.

**SMTP** (`quack-on-demand.smtp`, env `QOD_SMTP_HOST` / `_PORT` / `_USER` / `_PASSWORD` / `_FROM` / `_STARTTLS`): when `host` is unset (default), Main wires `LogMailSender` (logs recipient/subject, never actually sends); setting `QOD_SMTP_HOST` switches to `SmtpMailSender` (Jakarta Mail). `QOD_PUBLIC_BASE_URL` (`quack-on-demand.publicBaseUrl`, default `""`) is the externally-visible origin used to build the mailed reset link (`$publicBaseUrl/ui/reset-password?token=...`); left empty the link is host-relative and Main logs a boot warning.

**Self-service reset**: `POST /api/auth/forgot-password {tenant?, username}` is a public endpoint (no credential) that always returns 200 regardless of whether the account exists or has an email - anti-enumeration is load-bearing, and the lookup + send are decoupled so response timing doesn't leak account existence either. `POST /api/auth/reset-password {token, newPassword}` (also public) redeems the token. The token (`ResetTokenStore`) is a stateless, single-use, 1-hour HS256 JWT signed with the same secret as `QOD_SESSION_JWT_SECRET`; single-use is enforced not by a redemption ledger but by embedding a fingerprint of the password hash at mint time, so any password change invalidates every outstanding link. `qod auth forgot-password` / `qod auth reset-password` are the CLI equivalents; `qod user create/update --email` sets the column.

**Account lockout** (`quack-on-demand.auth.lockout`, env `QOD_AUTH_LOCKOUT_ENABLED` default `false`, `QOD_AUTH_LOCKOUT_MAX_FAILURES` default `10`) is opt-in. Enabling it requires a working SMTP relay - `BootPreflight.checkLockoutSmtp` refuses to start otherwise, naming `QOD_SMTP_HOST` in the error - because a locked-out user with no mail path would have no way back in. Lockout only ever applies to rows with a non-null `email`; a row with a non-email username and no email can never be locked no matter how many failed attempts, whereas the seeded superuser `admin@localhost.local` carries `email = username` and so is lockable. `DatabaseAuthenticator` checks the lock before bcrypt and, on a locked row, returns `AuthFailure.AccountLocked` -> REST `401 {"error":"account_locked","message":"account locked - use forgot password to reset your credentials"}` (same failure wins the FlightSQL handshake too). Failures accumulate atomically per row and reset to zero on any successful login. Recovery is either the self-service reset above or an admin password reset (`user/update` with a new `password`, or the CLI equivalent) - both unconditionally clear `failed_attempts` and `locked_at` as part of the password write.

### K8s backend - per-pod and per-pool Secrets

**No secret ever sits in a node process's environment or command line, on any backend** (a node user with SQL reads `getenv()` and `/proc/<pid>/{environ,cmdline}` of qod-node and of its wrapper script). `NodeSecretFiles` (`ondemand/runtime/`) owns the key list (`pgPassword`, `encryptionKey`, `extraSetupSql`, `objectStoreSql`, `QOD_NODE_TOKEN`, `QOD_NODE_AUTHZ_KEY`, `tenantDbInitSql`, `tenantDbInitSqlTrusted`, `tenantPoolInitSql`, `tenantPoolInitSqlTrusted`, `QOD_INIT_NONCE`, the `QOD_S3_*` / `QOD_AZURE_*` / `QOD_GCS_*` credentials, `NodeSecretFiles.CloudCredKeys`), mirrored by `SECRET_KEYS` in both spawn scripts and `_SECRET_KEYS` in `fleet_join.py` (`NodeSecretFilesSpec` pins all four). The default store's non-secret settings (`QOD_S3_ENDPOINT`, `QOD_S3_REGION`, `QOD_S3_URL_STYLE`, `QOD_S3_USE_SSL`, `QOD_AZURE_ACCOUNT_NAME`, `QOD_AZURE_CREDENTIAL_CHAIN`) are `NodeSecretFiles.CloudSettingKeys`, never files: a Kubernetes pod gets them as env (`KubernetesQuackBackend.cloudCredEnvVars`, built from both lists), a fleet assignment as `storeEnv` (`_CLOUD_SETTING_KEYS` in `fleet_join.py`, pinned by the same spec). A metastore supplies only its own two (`pgPassword`, `encryptionKey`, any spelling); every other file comes from the manager. The spawn script reads them from one file per key in `$QOD_SECRETS_DIR` (all but the token and the node key, which qod-node reads itself, and the nonce, which both read) and ignores (with a WARN) any that still arrives as an env var; the token is no longer argv `$2`. Local (`LocalQuackBackend`, sh and ps1) and fleet (`qod fleet join`) write a fresh owner-only directory (0700 / files 0600, owner-only ACL on Windows) with `QOD_SECRETS_DIR_EPHEMERAL=1`, which the script deletes right after reading; the launcher also deletes it on process exit (local) or once the node is up / failed / stopped (fleet), and sweeps stale ones at boot. `LocalQuackBackend` also drops the manager's own inherited credentials (`NodeSecretFiles.isInheritedSecret`: `*PASSWORD*`, `*SECRET*`, `*TOKEN*`, `*API_KEY*`...; `AWS_*` / `AZURE_*` / `GOOGLE_*` kept for DuckDB's credential chain). The psql CREATE DATABASE fallback in the script (only on the manager's `createDatabase` stamp, a DuckLake row of QoD's own server) uses a private `PGPASSFILE`, never `PGPASSWORD`. Users' own S3 keys never reach a node as a file or an env var either: qod-node fetches them per connection from the handle's replica and holds them only as that connection's secrets (decision 23).

`KubernetesQuackBackend` creates one Pod + one Service per node, plus up to four Secrets, all delivered as files of ONE read-only projected volume `qod-node-secrets` (mode 0400, which kubelet turns into 0440 group `fsGroup`, mounted at `/var/run/qod-secrets` = the pod's `QOD_SECRETS_DIR`), never as env vars or `secretKeyRef`s:
- **Per-pod token Secret** `qod-token-${nodeId}`. Holds the manager-minted bearer (`QOD_NODE_TOKEN`) the manager presents on calls to that pod's `/quack` endpoint, the node's key (`authzKey`, projected as the file `QOD_NODE_AUTHZ_KEY`), derived from the node-key secret and the node id so every start writes the same one, and a fresh init nonce on every write (`initNonce`, projected as `QOD_INIT_NONCE`). The pod's plain env carries its id as `QOD_NODE_ID` (not a secret; a metastore entry of that name is dropped). `discoverExisting` reads the Secret on manager restart to repopulate the in-memory token cache, so adopted pods don't 401 after a redeploy.
- **Per-pool federation Secret** `qod-fedsql--${tenant}--${tenantDb}--${pool}` (each name as a node id reads it). Holds the resolved federation SQL (`spec.extraSetupSql`) and the tenant-db's and the pool's initSql, each under the file name its trust gives it and only when non-empty; a pod projects only the keys of its own spec, so a pod started for a trusted text never reads a later untrusted one as trusted. GC'd when the last pod of the pool stops; rotation = update the Secret once, restart pods.
- **Per-pod object-store Secret** `qod-store-${nodeId}` when `spec.objectStoreSql` is non-empty.
- **Per-pool node-env Secret** `qod-nodeenv--${tenant}--${tenantDb}--${pool}` (each name as a node id reads it). Holds the sensitive metastore values, `TenantDb.NodeSecretEnvKeys` = `pgPassword` + `encryptionKey`, plus the manager's own object-store credentials (`NodeSecretFiles.CloudCredKeys`, formerly forwarded as plain env). The Secret keeps a key's spelling (`PgPassword`); the volume item maps it to the canonical file name. The volume items and the Secret's contents derive from ONE filtered map. GC'd with the last pod of the pool.

The labels `quack-tenant`, `quack-tenant-db` and `quack-pool` hold the name as it is, or `qod.<name>.qod` when a label value could not hold it (`PoolLabelValue`: `__merge`, `__maint`, `__br_<id8>`, any older name with `_` at either end, which an API server answers with a 422), everywhere they are written, selected on and read back. A node id is a Service name and the `quack-node-id` label, both at most 63 characters: on every runtime, `PoolSupervisor.nodeId` composes `quack--<tenant>--<db>--<pool>--<index>`, each name lowercase with `_` as `-`. Past 63, or with a name the rule below refuses, it keeps its start, with anything outside `[a-z0-9-]` read as `-`, and ends `-<hash>-<index>`, the hash being 16 hex characters of a SHA-256 of the tenant, tenant-db, pool and index as given, joined by a NUL (Postgres stores no NUL, so no name holds one). The index stays last because `MissingSlots` and `placementForNodeId` read it; a plain id has `--` before it and a hashed one a hex digit, so the two never meet. A branch's id is always hashed, its names holding `__`. A per-pool Secret is `<prefix>--<tenant>--<db>--<pool>`, or that first id's hash when it was hashed (`KubernetesQuackBackend.perPoolSecretName`). Only a fresh slot's id is composed; a node with a row keeps the id in it, so a node an earlier release started keeps `quack-<tenant>-<db>-<pool>-<index>`, past 63 too on the local and fleet runtimes, and `NodeCalls.MaxNodeIdLength` stays 255. Such a pod reads its per-pool Secrets under the old names until the manager next starts it (a container restart is not that): they stay until no pod in the namespace reads them, collected at each `start`, each `stop` and at boot in `discoverExisting` (`legacyPerPoolSecretName`, `collectLegacySecrets`). A merge node's id holds neither name and stays within 35; a maintenance node's cuts the database's name to stay within 63.

**The rule on names.** A new tenant, database or pool name, read lowercase with `_` as `-`, holds no `--` and neither starts nor ends with `-` (`Names.readsAsOneField`), so `--` splits a plain id back into its key and two pools can never read alike. A new tenant or database name holds only letters, digits and `_` (`Names.tenantNameRefusal`, `databaseNameRefusal`), and a new pool name is 1..63 letters, digits, `_` or `-`, starting with a letter (`Names.poolNameRefusal`). `Names.newCreateCouldMake`, the three together, is the one condition of a plain id and of what a manifest import reports: each name's own rule, short of what a create adds in composing a database's name (the tenant's prefix, not being the tenant's name). A rule narrowing what a new name may hold for another reason goes at the create it applies to, not in those refusals, where every stored key holding such a name would start hashing: a new tenant's letters-and-digits rule (`Names.normalizeTenantId`, which keeps two tenants from composing one database name) is one, and lives in `PoolSupervisor.createTenant` only. A pool can hold `-`, so `PoolSupervisor.createPool` refuses a pool whose converted name another pool of its database has, read from the store under a lock on the converted name: `409 pool_reads_alike`, naming it. The rule lives in the supervisor's three create functions, so REST, MCP, `qod serve` provisioning and the hosted signup, which calls the supervisor directly, all meet it: `400 invalid_id` for a tenant, `400 invalid_name` for a database or a pool. The SQL dialect and SCIM create none of these. The manager's own names hold `__` by design and are made by paths that do not ask: `createPool(internalName = true)` and `registerBranchTenantDb`; no request reaches them. Nothing stored is refused: an update never renames, and a manifest import keeps importing a name a new create would refuse, a database holding `-` included, with one ERROR per name (`ManifestImporter.namesANewCreateWouldRefuse`), so a backup always restores. A fresh slot of a key holding such a name takes the hash form; no stored id moves. Pools that already read alike get no boot report. `qodstate_node.node_id` is the primary key and `upsertNode` moves the row, so such a pair held one row per id, and at the first boot a node with a row keeps its id while a pool left with none starts in the new form (fleet: once a server is free). On Kubernetes a running pod keeps reading the old-named Secrets, whoever last wrote them, until the manager next starts it; a container restart is not that. Two pools of one database that differ only by `_` and `-` read alike in the new form too: on the local and fleet runtimes a fresh slot of the one on a stored id takes the other's id and they restart each other as before, and on Kubernetes each start writes the per-pool Secrets both read. Only recreating one under another name ends it, and on Kubernetes the other's nodes then need a restart, since deleting the first removes the Secrets they share. A label value past 63 characters still gets a 422: a name made before the rule with `_` at either end past 55 characters once wrapped, or a pool name past 63. So does a name holding anything a label value cannot hold, a space or a `/` among them, which `PoolLabelValue`'s wrap does not cure: such a pool's node id is valid, and it still cannot start on Kubernetes.

All referenced Secrets must exist BEFORE pod create (kubelet will not start a pod whose volume references a missing Secret), so `start(spec)` runs `ensureTokenSecret`, `ensureFederationSecret`, `ensureNodeEnvSecret` and `ensureObjectStoreSecret` first, then creates the pod. The node image entrypoint passes only the port. The mounted files stay readable inside the pod by a node user with unrestricted SQL (a superuser; tenant users' file reads are decided on the node), and nothing bounds what that credential reaches yet: a database without its own metastore credentials inherits `QOD_PG_USER` / `QOD_PG_PASSWORD`, the control plane's login, so one read opens the `qod` database and every tenant's catalog (and the Postgres server itself when that login is a superuser). The per-database least-privilege Postgres role (docs/superpowers/specs/2026-10-11-node-least-privilege-pg-role-design.md) would bound it, but is design only. Interim mitigation: tenant users cannot read the mounted files (the node refuses every file outside a tenant's authorized folders and the user's own S3 scopes to non-superusers, on every pool; per-pool lockdown and `QOD_NODE_LOCKDOWN` are gone, and a set `QOD_NODE_LOCKDOWN` refuses boot), and in the Helm chart `postgres.user` has no default (the chart `required`s it and documents a non-superuser `CREATEDB` role). The chart also `required`s `admin.password` or `admin.existingSecret` (nobody could log in otherwise: the manager has no static API key) and `fail`s on a non-empty `apiKey` value (an all-empty block left in an older values file passes).

**Upgrading:** pods created by an earlier manager keep their old env shape and are NOT migrated in place. Restart every node after upgrading, for example by scaling each pool down and back up.

### Fleet backend (bare servers, no Kubernetes)

`QOD_RUNTIME_TYPE=fleet` plus `QOD_FLEET_JOIN_TOKEN` and `QOD_INTERNAL_URL` (boot refuses without it: each replica's own plain `http://` address on the servers' private network, which every node calls for its verdicts). Linux/macOS servers join by running
`qod fleet join` (`cli/src/qod_cli/fleet_join.py`, a long-running process), which heartbeats `POST /api/fleet/heartbeat` (header
`X-Fleet-Token`, public at the guard only in fleet mode; the handler checks the token) and
runs the one node the reply assigns (its token and node key `authzKey` as secret files, its id as `QOD_NODE_ID`, a fresh `QOD_INIT_NONCE` minted per start, the tenant-db's and pool's initSql as `tenantDbInitSql` / `tenantPoolInitSql` files with their trust flags; the manager's own cpu/memory SETs ride `resourceSql`, which replaced `dbInitSql`) via the bundled spawn script, bound to `QOD_NODE_BIND`. Servers must run the manager's qod release: an older join process does not know the split assignment.
The manager's default store travels in the assignment too (issue #285), as on Kubernetes: for a node whose database has no store of its own (`objectStoreSql` empty), each heartbeat reply carries the manager's non-empty `CloudCredKeys` values as `storeSecrets` (secret files on the server) and its `CloudSettingKeys` values as `storeEnv` (laid over the node's environment), derived per reply by `NodeSecretFiles.managerStore` from the replica's own environment and never stored in the control plane, so every HA replica must hold the same `QOD_S3_*` and `QOD_AZURE_*` (DuckLake init already needs the S3 keys). `QOD_FLEET_NODE_S3_ENDPOINT` (`quack-on-demand.fleet.nodeS3Endpoint`) replaces `QOD_S3_ENDPOINT` there, the store as servers reach it, like `QOD_FLEET_NODE_PG_HOST`. `qod fleet join` takes only those names from the two maps (any other is dropped with a WARN once per pool and key) and never reads `QOD_S3_*`, `QOD_AZURE_*` or `QOD_GCS_*` from its own environment: one WARN at start names any it still holds. A rotated key reaches a server on its next heartbeat; a running node keeps the secret it started with until it restarts. An older manager sends neither map, so its nodes get no store keys from a current join.
Two tables: `qodstate_fleet_server` (identity, assignment; locked by claims) and
`qodstate_fleet_heartbeat` (server-reported state and capacity; rewritten every interval, never
locked by claims). `FleetQuackBackend` (`ondemand/runtime/`) claims with one
`UPDATE ... FOR UPDATE OF s SKIP LOCKED` plus a memory-fit predicate and waits for the server to
report `running`. Liveness comes from the database clock (`silent_seconds`), never the JVM's, so
HA replicas agree. `NoFreeServer(reason)` is the one failure the supervisor tolerates: the slot
stays pending and reconcile fills it when a server joins (`MissingSlots`). Silent past
`heartbeatTimeoutSec` = unroutable but kept; past `reassignAfterSec` = dead, respawned elsewhere
through `claimReplacing` (release the dead holder and claim the replacement in ONE store
transaction, rolled back when no server qualifies).
With no free server the dead server keeps its assignment and its node row, so if it returns
first its join process still runs the node at the same epoch and reconcile adopts it with no restart; a
drained or removed holder's node goes pending instead. On every runtime a started node is recorded
or stopped (#409): a spawn that fails, is cancelled, or cannot write a node's row (or a scale's new
target) stops every node it started that no row records (`spawnAll` for a batch, `startRecorded`
for a respawn or a restart), so no node runs that no row tracks, which on Kubernetes made every
later start of its id conflict with its pod. A cancellation reaches only the starts: once they
have returned, the target, the rows and the caller's cache update are one uncancelable step, so a
new pool is never left with rows this replica's cache does not hold. The server holding an assignment is the
truth for a live node's address and token: reconcile adopts through `QuackBackend.located` and
rewrites a node row that still names the previous server (a manager that died between the claim
and the node row write).
A claim is identified by `FleetClaim` (server, node id, the assignment's random token): the epoch
alone repeats once a server row is deleted and the server joins again. A start waits for its own
claim (`FleetClaimLost` once the server holds another claim, a newer one of the same node included)
and its failure releases only that claim (`releaseClaim`). The orphan release of discovery is
`releaseOrphanClaim`, which judges again at the write, holding the server row and then its heartbeat
row, whether the claim is the one read, older than the startup timeout and not tracked by a node row,
and whether the server's latest report says the claim's node does not run, read only as a report
about that claim (`FleetServerStore.orphanReportReleases`): a report naming another claim's token
(`node_token_sha256`) keeps it, and a `none` counts only when recorded after the claim. So a
maintenance or merge node (no node row by design) that reports `running` meanwhile is kept, and so is
a node whose start returned meanwhile. Once the server has been silent longer than the fleet calls a
server dead (the larger of `QOD_FLEET_HEARTBEAT_TIMEOUT_SEC` and `QOD_FLEET_REASSIGN_AFTER_SEC`, on
the store's clock; never with `QOD_FLEET_REASSIGN_AFTER_SEC=-1`, where only a drain frees such a
claim), the threshold at which reconcile moves a dead server's pool nodes, any claim with no node row
is released whatever the last report, a `running` maintenance or merge node's included. Discovery
runs only at boot and on promotion, so nothing releases such a claim in between. A report without a
digest (below) is judged by its state alone, so a late `stopped` of a server's previous claim can
still release a maintenance or merge claim in flight there until its `qod fleet join` is upgraded. A started fleet node's row is
written through `ControlPlaneStore.publishNode`, which locks the server row FOR SHARE and checks
that the claim still holds in the same transaction: the orphan release (FOR UPDATE) and that write
are ordered, so the release either reads the row or comes first and leaves no claim to write (the
start's node then has no row, and reconcile starts the slot again). `publishNode` is abstract on the
store trait, so no store or wrapper inherits an unfenced write. A started node enters the
supervisor's pool cache only once its row is written, so a refused node never enters it: it is left
out of a create's, scale-up's or resume's answer, and reconcile claims the slot afresh (a refused
respawn or row rewrite drops the stale row, and with it any quarantine). A node restart whose replacement loses its claim before its row is written answers
`503 claim_lost` (retryable, `SupervisorError.ClaimLost`, audited as an error): the row, the cache
and any quarantine stay as they were, the stopped node reads unhealthy, and reconcile respawns it as
for a crash, quarantine included, unless that respawn finds no free server or loses its claim too,
when the row and the quarantine go. No other path inserts a node row: `setMaxConcurrent` changes
only a row that exists (`setNodeMaxConcurrent`) and runs under the pool lock, which a pool's create,
scale, reconcile pass, restart, resume, suspend and delete hold, every start through its
publication; so a set waits for whatever holds that lock (a drain or a create of several nodes has
no bound of its own; a node start alone takes up to the backend's startup timeout), applies to the
node the pool then holds (a restart's replacement included), and answers `404 not_found`, nothing
changed, for a node with no row. A publication writes the max concurrency the node was started with,
and a restart's replacement takes its row's. `scale` and `deletePool` act on the pool's node rows
read from the store once they hold the lock, never on this replica's cache alone, which can lag a
peer's write: a delete stops every node a row names (on a fleet, releasing its claim) and every
cached one before it deletes any row, and a scale counts, numbers and removes nodes by those rows
(a scale-down selects the surplus nodes with the highest slot index) and drops a cached node no row
names, so a replica whose cache is behind neither leaves a peer's node running past the target nor
starts a node over a peer's claim. A scale also reads the pool's own row there
(`PoolSupervisor.storedPool`): it compares the target asked for with the stored one, never the
cached one, persists a changed target even when no node moves, writing over the row it just read
(so a peer's disable written since is kept), refreshes the replica's cache with that row's target and
the node rows, and refuses a pool the row holds suspended (`stopPool` stops such a pool as
suspended).
`setPoolDisabled`, `setPoolResources` and `setPoolTemplate` take no pool lock. A drain is one
transaction under the server row's lock (`drainServer`): unschedulable, then the release of what the
server holds, so neither a claim made after an undrain nor a node another manager moved elsewhere is
released. `release(nodeId)` stays for a stop (a pool node's stop holds its pool lock; a maintenance
or merge node's id is unique per run, which is what makes the maintenance reaper's and liveness
watch's stops safe, as they hold no pool lock) and inside `claimReplacing`. A start takes a stored
node state as the answer to its claim only when the report names the claim's token: `qod fleet join`
sends the SHA-256 of its assignment's token (`node.tokenSha256`), kept in
`qodstate_fleet_heartbeat.node_token_sha256` with the time of the heartbeat that wrote it
(`node_token_sha256_at`, Liquibase `0063`). The heartbeat judges its state against an unlocked read
of the server row and is stamped with its transaction's start, so neither the epoch nor the stamps
can tell a report about the previous claim from one about this claim. The fleet row answers the
digest only when `node_token_sha256_at` is the row's `last_heartbeat_at`: a heartbeat recorded by a
manager of an earlier release writes the state and the time but neither digest column, so its report
has no digest. A report without a digest (that one, or one from a join process of an earlier
release) is judged by `last_heartbeat_at > claimed_at`, as before. These guarantees hold once no
manager of an earlier release, and none of its writes in flight, remains: such a manager still
releases by node id.
Join approval (Liquibase `0041`): a new server row starts unapproved and the claim query skips
it (`AND s.approved`), so a pending server never receives an assignment or its credentials. The
heartbeat handler resolves the client address from the TCP peer (`X-Forwarded-For` only when the
peer is in `QOD_FLEET_TRUSTED_PROXIES`, walked from the right; unknown never matches) and
auto-approves when it is in `QOD_FLEET_AUTO_APPROVE` (default `0.0.0.0/0,::/0`, boot WARNs while
open; empty = none). Pending servers are re-judged every heartbeat, approved ones never; an
accepted re-address (drained server) resets approval and is judged again. Approval is bound to the
source it was granted from (`approved_source`, Liquibase `0042`: the auto-approving heartbeat's, or
the latest source on an admin approve): a heartbeat from another source is refused
`409 source_change_refused` with nothing written, unless that source is itself in the list (rebind)
or the server is drained and unassigned (approval reset, judged again). An approved row with no
binding (the 0042 upgrade leaves every earlier server unbound; not backfilled, since the advertised
host is self-reported and differs from the source behind a proxy or NAT) binds only to a known
source inside the list; from anywhere else it is refused `409 approval_unbound` with nothing
written, unless drained and unassigned (approval reset, judged again): drain it, approve it
once it shows as pending, then undrain it.
Admin approve refuses `409 source_unknown` while the server's latest heartbeat has no known source
(`ApproveResult.SourceUnknown`), so an approval never starts unbound. The drain window is closed: no re-address while the row still holds
an assignment (drain flips unschedulable, then releases), and the heartbeat never returns an
assignment to an unapproved row or to a source the row is not bound to. `qod fleet approve` /
`POST /api/fleet/server/approve` approves by hand (recording the approving user in `approved_by`); `remove` forgets approval and also accepts a
live pending server. Existing rows were backfilled `approved_by = 'upgrade'`. Design:
docs/superpowers/specs/2026-09-26-fleet-join-approval-design.md.
A known name reporting a new address is refused unless drained and unassigned (shared-token takeover guard).
Server labels (design: docs/superpowers/specs/2026-11-26-fleet-labels-design.md): `qod fleet join --label k=v` (repeatable) or `QOD_FLEET_LABELS=k=v,k2=v2` (ignored when any `--label` is given), Kubernetes label rules, at most 64; invalid exits 2 at start and the manager refuses `400 invalid_labels`. Labels ride every heartbeat into `qodstate_fleet_server.labels` (existing column); an unchanged set writes nothing and takes no row lock, a refused heartbeat writes nothing, a join sending none leaves them. `FleetQuackBackend.supportsPlacement` is true: a cohort node's claim takes only servers whose labels contain its `nodeSelector` (exact, case-sensitive), then fewest labels the selector did not ask for, then oldest, so pools without cohorts and maintenance/merge nodes take plain servers while any is free (a preference, no reservation). No match is `ClaimMiss.NoneMatch` / `none_match`; per pool `none_match` > `none_fits` > `none_free`. Tolerations are ignored (one WARN per pool). Labels are read when `qod fleet join` starts, so relabeling means restarting it, which restarts its node, and the node may come back on another server: drain the server first. A slot's cohort is its position in the creation layout (index modulo its size) on every backend, which also fixed a refilled Kubernetes cohort slot losing its placement. Labels are self-declared by any holder of the join token: placement, not isolation.
`QOD_FLEET_EPHEMERAL=local` runs maintenance and merge nodes on the manager host instead of a
fleet server. Manager-to-node is plain HTTP: fleet mode needs a private network.
Containers: one image for every role, the root `Dockerfile`, dispatched by
`deploy/docker/qod-entrypoint.sh` on its first argument (none or `manager`: the manager with
`-XX:+ExitOnOutOfMemoryError` ahead of `JAVA_OPTS`; `worker`: `qod fleet join`, requiring
`QOD_FLEET_NAME` and `QOD_FLEET_ADVERTISE_HOST` and publishing the node port under the same number;
anything else: the jar). It needs nothing writable or downloaded at run time: every extension a node
or the manager's own DuckDB loads is pre-installed in `quack`'s `~/.duckdb`, and qod-node is
installed at `/opt/qod-node` (`QOD_NODE_BIN`, `QOD_SPAWN_SCRIPT`, which both the manager and `qod
fleet join` honor). `starlakeai/quack-on-demand-worker` is a deprecated alias,
`deploy/docker/worker-alias.Dockerfile` (`FROM` the image, `CMD ["worker"]`). `qod healthcheck
manager|worker` are its healthchecks (the worker's reads `heartbeat.json` in the join state
directory), and `qod fleet join --spill-dir` sweeps a server's own spill directory at start.
`host_capacity` reports cgroup limits, and `QOD_FLEET_NODE_PG_HOST` / `_PORT` rewrite the managed
Postgres address in assignments only (`NodePgAddress`), as `QOD_FLEET_NODE_S3_ENDPOINT` does the store's. `deploy/docker/docker-compose.fleet.yml` layers fleet mode
with two workers on a separate network onto the bundled stack; its workers hold no `QOD_S3_*`. Design:
docs/superpowers/specs/2026-10-05-fleet-docker-design.md.
Fleet backend design: docs/superpowers/specs/2026-09-25-fleet-backend-design.md.

### Manager module SPI (hosted-service plug-in)

`ai.starlake.quack.spi` defines `ManagerModule`: jars on the classpath declaring
`META-INF/services/ai.starlake.quack.spi.ManagerModule` are loaded at boot
(`ModuleLoader` in `ondemand/module/`), get their Liquibase changelog applied
(`qodhosted_*` tables on the control-plane DB), contribute Tapir endpoints /
public path prefixes / static SPA mounts to `ManagerServer`, receive async
`ManagerEvent`s (bounded lossy queues - freshness signals, not ledgers), and can
register HA-leader-gated recurring tasks. Zero-module boot is unchanged OSS
behavior. See docs/superpowers/specs/2026-07-18-manager-module-spi-design.md.

### Platform staff and console pages (issue #274)

A **staff** user is a `qodstate_user` row of kind `staff` with tenant NULL (a CHECK constraint,
`ck_qodstate_user_staff_tenantless`, in changeset `0061-platform-roles`, which the supervisor
checks first, `400 invalid_kind`). It holds platform roles, never tenant roles or groups. Three tables
(`0061`): `qodstate_platform_role` (names unique ignoring case, a `lower(name)` index),
`qodstate_platform_role_permission` and `qodstate_user_platform_role`, both cascading. A role
bundles permission names that manager modules declare, `<module name>.<rest>` over `[a-z0-9._]`;
the `platform.` prefix is reserved for core, which declares none, so a staff user can do nothing in
core that a non-admin cannot. A superuser stays tenant NULL + kind `admin` and holds every
permission implicitly. A stored permission no loaded module declares is kept, inert, and boot prints
one stderr `WARN:` line per such role and permission (`PlatformPermissionReport`). Superusers manage
it all (`403 superuser_required` otherwise): REST `GET /api/platform/permission/list`,
`GET /api/platform/role/list`, `POST /api/platform/role/create|update|delete`,
`GET /api/platform/staff/list`, and `user/create` / `user/update` with `kind: "staff"` and
`platformRoles` (omitted on update keeps the set, `[]` clears it, a kind change away from staff drops
it, `admin` to `staff` meets the `last_superuser` guard, and a `user/create` naming an existing
superuser with another kind is `409 name_taken`, nothing written, as the create upserts and would
otherwise demote it past that guard); CLI `qod platform permission list`,
`qod platform role list|create|update|delete`, `qod platform staff list`, `qod user create|update
--kind staff --platform-role NAME` / `--clear-platform-roles`; the console's Settings > Staff page.
No MCP tool (`McpCoverageSpec` exclusion).

**Resolution.** `PoolSupervisor.staffPrincipal(username)` reads the enabled tenant-less staff row and
its permissions through a cache (60 s, 10000 entries, served only under the policy generation it was
loaded in) cleared with the effective-set cache in `invalidateEffectiveCacheLocal`, so every RBAC or
user write, a peer's `qod_rbac` and the snapshot refresh drop it. `CredentialScopes`
(`ondemand/auth/`) is the one resolver from a credential (session JWT, then PAT) to its session and
scope, used by the guard, the handlers, whoami and `ManagerContext`: a staff session is checked
against its live row on every request, so it ends at once when the row stops qualifying (disabled,
deleted, no longer staff) although its JWT is still valid, and its scope is built from the row alone
(never superuser, no tenant, the row's permissions), never copied into the JWT. A staff PAT gets its
owner's permissions unless it has `dropAdmin`, which collapses it to none. Staff sign in through the
bare `/ui/` login (`LoginRealm.System`: password, or system OIDC under `identitySource=oidc`); a
tenant login never binds a staff row, and an identity holding an admin grant signs in as that admin.
The session's role is `staff`, `LoginResponse.staff` and whoami's `staff` / `permissions` say so.
Under system OIDC a staff user's QoD user name must equal the IdP's `preferred_username`: a row
matched only by verified email signs in, then every request answers 401, as the live check looks the
row up by name (it fails closed). Only staff sessions are checked live: an admin session whose row is
demoted to staff keeps its REST superuser rights until its JWT expires (the known session revocation
gap). Staff is read from a tenant-less row only: a session or PAT naming a tenant is never staff,
whatever its role or kind reads (`ManagerServer.isStaffSession`, `PatAuthenticator.sessionOf`).

**Guard.** `ManagerServer.apiKeyGuard` gives a staff session or PAT its own allowlist, everything
else `403 admin_required`: `StaffProfilePaths` (whoami, logout, its own PATs; an explicit list, so
the S3, pool, usage, statement and undrop profile routes stay closed, and so does the Starlake SSO
ticket: staff hold no Starlake grant), `GET /api/console/pages` (`ConsolePagesPath`) and the
`staffPathPrefixes` modules declare, matched on whole decoded segments, never the joined path. On a
staff prefix the guard skips the URL tenant check for staff, so the module decides with
`PermissionCheck`. **A module route under a staff prefix that forgets its permission check is
therefore open to staff holding no permission and to every tenant admin**, since the guard admits
admins to every `/api` route.

**Data plane.** Staff have none. `PoolSupervisor.authorizeHandshakeDetailed`, the gate of every data
path, binds a tenant-less row only when its kind is `admin` and refuses any other as an unknown user
(PR #275), so a staff row is refused on FlightSQL, the native front door, MCP `run_sql` and the admin
REST SQL routes; `/mcp` refuses a tenant-less PAT whose owner is not `admin`
(`McpRoutes.admitsPat`, 401), and `RestAuth` refuses every tenant-less PAT on `/data/v1`. A staff
row therefore never reaches `AuthzDecider`, which is why the platform role tables carry no
policy-version trigger.

**SPI.** `ManagerModule` gains `permissions: List[PlatformPermission]`, `staffPathPrefixes` and
`consolePages: List[ConsolePage]`, all defaulted and read after `start()`.
`ModuleSurfaces.validate(modules, ModuleSurfaces.coreApiSegments)` runs in Main after
`moduleStart` and before the server is built, and its refusal aborts the boot naming the module and
the item. A module that declares any of the three needs a `[a-z0-9-]+` name, unique among such
modules, that is not a core `/api/<segment>` (`coreApiSegments`: every core endpoint's first segment
plus the reserved `platform` and `console`), since the guard trusts a staff prefix to cover only that
module's routes. Its permissions must be `<module name>.<rest>`, not `platform.`, declared once
across all modules; each staff prefix must lie under `/api/<module name>/`; each page id is
`[a-z0-9-]+`, once per module, its permission one the module declares, its bundle under one of the
module's own static mounts. Prefixes and bundles are checked segment by segment (plain segments over
`[A-Za-z0-9._-]`, none empty, `.` or `..`; a root mount covers no bundle). `ManagerContext` gains
`platformCallerOf: Option[String] => Option[PlatformCaller]` (stable SPI, in `spi/Platform.scala`
with `PermissionCheck.require`, `403 permission_required` naming the permission, and
`PlatformCaller.auditDetail(p)` for the module's audit row). It answers None for a tenant user or a
credential that does not resolve, and may answer `Some` with no permissions (a staff user whose roles
grant nothing): check `has`, never `isDefined`. It can read the database (a PAT, a cold staff cache),
so call it inside `IO.blocking`.

**Console pages.** `GET /api/console/pages` answers the pages whose permission the caller `has`
(`{pages: [{module, id, label, path, bundle}]}`, module load order then declaration order; a tenant
user gets none). The page route is `/ui/x/<module>/<id>` (`ModulePage`, `ui/src/modules/`). A
superuser sees a Platform section beside the rest of the nav; a staff user gets a staff layout,
the Platform section and Settings > Profile only, lands on their first page or on Profile when they
have none, and a route they cannot see redirects there. Console contract 1: the bundle exports
`qodConsoleContract = 1` and `mount(el, ctx)`, which returns its unmount function or a Promise of
it; `ctx` holds `contract`, `apiBase` (`/api`), `basePath`, `user` (`{username, superuser,
permissions}`), `subpath`, `onLocationChange(cb)`, `navigate(path)` (relative to `basePath`, never
leaving the page, or an absolute `/ui/...` path), `theme` (always `dark`: the console has no light
theme) and `onUnauthorized()`, which ends the session the way the console's Sign out does, under
OIDC a full IdP logout. The CSS tokens of `ui/src/styles.css` (`--bg`, `--bg-elev`, `--bg-card`,
`--border`, `--text`, `--text-mute`, `--text-soft`, `--accent`, `--accent-fg`, `--good`, `--warn`,
`--bad`, `--link`, `--shadow`, `--radius`, `--mono`, `--sans`) are the styling contract. A failed
import, another contract, a throwing mount or a mount returning no function shows an error panel
naming the module; each mount renders into an element of its own, so a slow mount the viewer left
cannot overwrite the next page. Full contract: the SPI design doc's "Console page contract 1".

**Console links.** `ManagerModule.consoleLinks: List[ConsoleLink]` (defaulted, read after
`start()`, in `spi/Platform.scala` with `ConsoleLinkAudience` `Tenant | Staff | Everyone`) adds
entries to the console sidebar that show one of the module's own pages (a tenant portal) inside the
console. `ModuleSurfaces.validate` checks each for every module, with or without a platform
surface: id `[a-z0-9-]+` once per module, a non-blank label, and an `href` that is an origin-relative
path of plain segments (a trailing `/` allowed) at or under one of the module's static mounts, a
root mount covering every path. The links ride the open `GET /api/config/client` (`consoleLinks`,
audience on the wire `tenant` / `staff` / `everyone`), so no guard change was needed and anyone can
read them: never a secret in a link, and the target page gates itself. The console
(`ui/src/nav/consoleLinks.ts`) puts them at the top of every layout's sidebar: a tenant admin or a
regular user sees `tenant` links, a staff user or a superuser `staff` links, everyone `everyone`
links; each opens a console panel at `/ui/link/<module>/<id>` (`ui/src/modules/LinkPanel.tsx`) that
frames the page in the content area, the sidebar kept; a link the session
may not see redirects to its landing page. The page is same-origin, so the session cookie rides, and
it must not forbid framing (no `X-Frame-Options` / `frame-ancestors` on the module's mount).
A link takes an optional `group: ConsoleLinkGroup` (`Top` by default, or `Audit`; wire `top` /
`audit`, `group` on each `consoleLinks` entry): `Audit` puts it under the Audit group, after its own
entries, so it shows to tenant admins on a deployment with telemetry like that group
(`groupedLinkItems` / `withGroupLinks` in `consoleLinks.ts`); the panel route serves it all the same.

**Manifest.** A top-level `platformRoles` section (`name`, `description`, `permissions`) and each
tenant-less user's `platformRoles`. Import upserts the listed roles by name, ignoring case, and
leaves unlisted roles in place; every tenant-less user the manifest lists gets exactly its listed
set (a non-staff row none). A staff user's role must be defined in the manifest's own
`platformRoles`, else the import is refused. An undeclared permission imports, inert.
Design: docs/superpowers/specs/2026-11-21-platform-staff-roles-console-pages-design.md.

## Configuration

Every scalar in [src/main/resources/application.conf](src/main/resources/application.conf) accepts a `QOD_*` env-var override (or `PROXY_*` for FlightSQL edge keys). Prefer env vars over editing the conf - the conf is bundled into the jar at build time. Defaults: `:20900` REST, `:31338` FlightSQL (TLS on), Postgres `localhost:5432` user `postgres` / `azizam`, admin users `admin@localhost.local` and `admin` with NO built-in password (chosen at the first `qod start` / `qod serve`, or `QOD_ADMIN_PASSWORD` on first boot; `scripts/run-jar.sh` exports `admin` for dev only). `quack-on-demand.defaultMetastore.dataPath` ships with a developer machine's absolute path - override it before running outside that environment.

`QOD_SESSION_JWT_SECRET` needs no pinning: when it is unset, the first boot generates the session secret and stores it in the control-plane database, and every restart and HA replica reads it (see "Session model"; no secret is ever printed). Pin one only when another service must verify the sessions (Starflow). The static API key is gone: a non-empty `QOD_API_KEY`, or `quack-on-demand.apiKey` in an operator's config file, is ignored with a stderr warning naming the replacements (a PAT from `qod auth pat create`, or a `qod login` session), and an empty value passes silently; `qod start` / `qod serve` warn too, naming where it is set, and never pass it to the manager. Right after the retired-setting gate, boot refuses an empty FlightSQL auth chain (`BootPreflight.checkEdgeAuthAvailable`; `AuthenticationService.configuresProvider` mirrors the chains the service builds): with no basic and no bearer provider the FlightSQL edge (which has no enable switch) and the Quack front door would admit no client, since `EdgeHandshake` refuses every connection when the chain is empty. So `QOD_AUTH_DB_ENABLED=false` boots only with a Keycloak or Azure password backend or a bearer provider (`JWT_SECRET_KEY` / `JWT_PUBLIC_KEY_PATH`, `QOD_AUTH_GOOGLE_ENABLED`, `QOD_AUTH_AWS_ENABLED`); system-scope OIDC gates only the admin UI and REST, adds no FlightSQL provider, and is refused at boot as the only provider. Then boot refuses when nothing could ever create a session (`BootPreflight.checkLoginAvailable`, over `AuthenticationService.configuresPasswordProvider`): no password backend (`QOD_AUTH_DB_ENABLED=false` and no Keycloak or Azure password backend) and no system-scope OIDC sign-in, which counts only with `QOD_MGMT_IDENTITY_SOURCE=oidc` and both `QOD_MGMT_OIDC_ISSUER_URL` and `QOD_MGMT_OIDC_CLIENT_ID` set, so a bearer provider alone needs system-scope OIDC too. Both auth refusals read the configuration alone and run at the top of `bootManager`, before it opens any socket (with `QOD_PG_EMBEDDED` the embedded Postgres is already up, and stopped again on the refusal). Automation uses PATs, and `qod admin reset-password` recovers a superuser (`--username <name>` also re-enables a disabled one).

`federation.secretStore` defaults to `dispatch` (route per secret by externalRef prefix). The `aws-sm` / `gcp-sm` / `azure-kv` / `vault` single-backend modes are refused at config load -- their resolvers are stubs that `NotImplementedError` at node spawn. Under `dispatch` mode the stubs stay wired but the runtime error spells out the supported alternatives (`postgres` inline value, `env:` prefix).

## Operator runbook

[plugins/qod/skills/quack-on-demand/SKILL.md](plugins/qod/skills/quack-on-demand/SKILL.md) is the operator runbook: `qod` CLI recipes for tenant/pool/ACL CRUD, typical failure modes. When the user asks operational questions ("how do I create a pool", "why is auth failing"), prefer the patterns there over reinventing them. It is deliberately checkout-free (it must work for users who only installed the CLI or the Claude Code plugin) - never add repo paths, scripts, or sbt invocations to it. The wheel bundles a copy at `cli/src/qod_cli/skills/quack-on-demand/SKILL.md` (served by `qod skill install`); `cli/tests/test_skill_freshness.py` fails until the copy is refreshed after any skill edit.

## Things to avoid

- **Don't disable JVM forking** in build.sbt - see "JVM forking" above.
- **Classify every function and setting at a DuckDB pin bump** (and whenever qod-node registers a
  function or a node starts loading another extension). Nodes refuse an unclassified one to
  non-superusers ("function <name> is not classified"). Run `DUCKDB_CLI=<the node's release duckdb>
  scripts/dev/gen-qod-node-classification.sh` (it rebuilds `native/qod-node/functions.json`,
  `settings.json` and `macros.json` from the host's qod-node build and the release CLI with every
  extension a node loads, then the generated `src/main/resources/authz/function-classes.tsv`,
  `setting-classes.tsv`, `native/qod-node/file-functions.txt`, `admitted-table-functions.txt` and
  `native/qod-node/src/function_classes.inc`), review every `review:` default it prints, change the rule tables in
  `scripts/dev/classify-qod-node.py` where a default is wrong (a setting is `session` only when changing
  it for one session cannot reach credentials, files, I/O endpoints, resources or other sessions), then
  rebuild qod-node. `FunctionClassesSpec` (its fixture case needs `python3`), `FunctionClassesHeaderSpec`
  and `SettingClassesSpec` fail until the tables and the JSON agree; `InitSettingsAllowlistSpec` fails
  when a setting of the tenant initSql allowlist changes class. The classifier makes a built-in
  scalar macro whose body reaches a catalog listing superuser-class (`pg_get_viewdef`: with the
  gateway screens gone it would print every view's SQL); that rule reads scalar macros only, so
  review any new built-in table macro that reads a listing by hand (DuckDB 2.0.1 has none).
- **Add every new RBAC table to the policy-version trigger.** `qod_bump_policy_version()` (Liquibase
  `0050`, extended by `0051` and `0052`) bumps `qodstate_tenant.policy_version` on writes to the
  tables it is attached to, and `qod_bump_every_policy_version()` (`0054`) bumps every tenant on a
  change to the data-path deny set, a row's object-store keys included (`0057`; attach a new source of data folders to that one); a table that changes what a principal may do but is not attached (a new
  grant or policy table, a new tenant ACL column, a new source of data folders) never invalidates
  cached verdicts, so nodes keep allowing for up to the verdict's 60 s. Attach it in the same changeset
  that creates it. The one exception is the platform role tables (`0061`): staff never reach the
  node decider, so they change no verdict, and bumping every tenant on a staff edit would flush
  every node's verdict cache for nothing.
- **List every new Liquibase changelog file in `src/main/resources/release/upgrades.json`**, under
  the entry of the release it ships in (`changesets`), and set that entry's
  `rollback_without_restore` false with a reason in `rollback_blocked_by` when the change is one way
  (a drop, rename or type change, a new NOT NULL, a DuckDB or DuckLake bump that migrates
  catalogs). `release_manifest.py --check-pins` (every pull request) refuses an unlisted file and a
  drop, rename or type change under `true`. The same file is the boot's release gate
  (`ReleaseGate`, around the core Liquibase apply in `Main`; rows `last_version` and `schema_floor`
  of `qodstate_release`, Liquibase `0059`): a manager refuses a control plane last run by a release
  older than its `min_from_version`, and one whose `schema_floor` (raised by a one-way release) is
  above it. `release.sh` and release.yml's next-snapshot job add the next release's entry
  (`--add-release`); release notes get its Upgrading block (`--upgrade-notes`).
- **A node S3 secret is scoped to a data path and names every key.** DuckDB signs a URL with the
  secret of the longest matching scope, and httpfs fills any key a secret lacks from the session's
  `s3_*` settings. An unscoped or bucket-wide node secret would sign users' URLs with the node's keys
  (qod-node's screen then refuses every URL it shadows), and a missing key lets a session supply it.
  The spawn scripts' `qod_data_s3` / `qod_db_store`, `ObjectStoreSecret` and qod-node's `qod_uc_*`
  name `KEY_ID`, `SECRET`, `SESSION_TOKEN`, `REGION`, `ENDPOINT`, `URL_STYLE`, `USE_SSL`,
  `KMS_KEY_ID`, `URL_COMPATIBILITY_MODE` and `REQUESTER_PAYS` (re-check that list against httpfs's
  `S3AuthResolver::ReadConfig` at every DuckDB pin bump).
- **Don't invoke `scripts/spawn-quack-node.sh` directly** - it's spawned by `LocalQuackBackend` with the right `<port> <manager-marker>` argv, its secrets (node token and node key included) as files in a private `QOD_SECRETS_DIR`, and the env contract (`QOD_NODE_ID` included: it refuses to run without one). Manual invocation will leak ports and confuse the supervisor.
- **Refresh the bundled copies whenever you touch `scripts/` or the operator skill.** The CLI wheel ships its own copies at `cli/src/qod_cli/scripts/spawn-quack-node.{sh,ps1}` and `cli/src/qod_cli/skills/quack-on-demand/SKILL.md`. Nothing generates them: a plain `cp` is the mechanism, and `cli/tests/test_demo.py` / `test_skill_freshness.py` are the only enforcement. Editing a canonical script without refreshing its copy fails those tests in a way that reads like an unrelated pre-existing failure.
- **Never put two statements on one line of SQL fed to the DuckDB CLI** (the demo seeder, the loaders). When a statement fails, the CLI skips the rest of that line, so a failing `INSTALL` would silently skip the `LOAD` after it. A single statement may span several lines. (qod-node splits a node's init SQL on DuckDB's own tokenizer, so this does not bite there.)
- **Don't edit the bundled `application.conf` for local tweaks** - set the `QOD_*` env var instead, or the change vanishes on the next `sbt assembly`.
- **Always tear the manager down with `scripts/stop-jar.sh`, never an IDE/JVM kill** (or a bare `kill` of the java PID). Each node's qod-node lives exactly as long as its `spawn-quack-node.sh` wrapper (it watches the wrapper's process), so an unclean manager exit leaves the wrappers, reparented to PID 1, and their nodes running and holding node ports `21900+`. The next manager adopts a live leftover it has a row for, or stops it before replacing it (`LocalQuackBackend.stopStray`), and skips any other port something listens on (`PortAllocator`), so its own nodes come up; a leftover with no row (a merge or maintenance node, or any node after a NUKE) keeps its memory and port until swept, and a merge node left this way can hold many GB; one bound to another address (`QOD_NODE_BIND`) goes unseen. Recovery: kill the orphans with `scripts/kill-quack-nodes.sh --port <that manager's REST port>` (`--all` is the explicit blunt reset that sweeps every node on the host, every manager's, and the only mode that matches the orphans of a released manager from before the per-manager marker, whose wrappers carry the node token where the marker now goes; `--unmarked` matches only wrappers whose argv ends at the port, which at HEAD means a `qod fleet join` node on this host). `stop-jar.sh` does SIGTERM -> wait -> SIGKILL and reaps its own manager's children, so it never leaves its own orphans; other managers' nodes it deliberately leaves alone (it counts only port-only `--unmarked` wrappers in its note, so an earlier release's orphans go unreported). Stops are per-manager: the wrapper argv and node directory carry the manager's marker `<rest-port>-<boot id>`, and `stop-jar.sh` / `stop-jar.ps1` / `qod stop` / `kill-quack-nodes.sh` only touch the nodes of the manager on their `QOD_ON_DEMAND_PORT`, so stopping an isolated test stack never takes down the nodes of the manager on :20900. Ctrl-C on a foreground `run-jar.sh` (or `qod start`) is safe: both supervise the JVM in its own process group and turn the interrupt into that same teardown.

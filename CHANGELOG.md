# Changelog

## 0.17.0

### Upgrading

- **Restart every node after upgrading: this release speaks node protocol 14** (session handle
  version 12). A node an earlier release started refuses this manager's handles, the health probe's
  included, so it is never routed to until it restarts; on Kubernetes pull this release's node
  image, and fleet servers need this release's `qod fleet join`. Only a node of this protocol reads
  the task a handle now carries, which is why an older one may not serve. A protocol 14 node of an
  earlier snapshot build answers plan facts format 2 to 5 (started before grouping sets were
  distributed, before key ranges, before shared scans, or before merged columns), so its
  statements run on one node (`facts_unreadable`) until it restarts; this release's plan facts are
  format 6 and its stage graphs format 3, which carry the key range each read keeps and the shares
  a run takes. Until every node restarts, a node of an earlier build that writes a run's stages
  may refuse a graph of this release (the manager logs `bad_stage_graph` at ERROR); the statement
  then runs on one node, so the answer is never wrong.
- **Liquibase 0062 names every stored row policy and is one way.** Each policy becomes `<role>_all`
  (the role name lowercased, cut to 50 characters; `_2`, `_3` on a clash within a table). Rolling
  back needs a restore, so back up the control-plane database first.
- **Scripts and clients must change.** Admin SQL using `FOR ROLE` in a policy statement or
  `CREATE OR REPLACE ROW POLICY` is refused with a hint and must be rewritten. REST
  (`/api/role/row-policy/create`) and MCP (`create_row_policy`) callers must send a `name`.
  `SHOW ROW POLICIES` now lists the name first and adds the command, so a script reading its
  columns by position must change.
- **Finish the rollout before creating, altering or dropping row policies:** an older replica's
  `CREATE OR REPLACE ROW POLICY ... FOR ROLE` replaces one of the role's policies on the table and
  deletes the others, its `DROP ROW POLICY ON <table> FOR ROLE <role>` deletes every policy of that
  role on the table, named ones included, and its creates fail.
- **Upgrade the `qod` CLI:** `qod role row-policy create` needs `--name`.
- **Fleet: upgrade `qod fleet join` on every server with the managers.** A join process of this
  release reports the SHA-256 of its assignment's token, which the manager needs to tell a report
  about a new claim from a late one about the server's previous claim. Until a server runs it, a
  start on that server is confirmed by time as before, and a new leader's discovery judges that
  server's reports by their state alone, so a late report about its previous claim can still
  release a maintenance or merge node running there. The claim fencing (see Fixed) holds once no
  manager of an earlier release, and none of its writes, remains. The order is free: both releases
  read each other's heartbeats.

### Breaking

- **Git no longer holds the qod-node binaries.** CI builds them for every release, snapshot and
  image, so released jars, wheels and images still bundle them. A jar, qod wheel or image built from
  a checkout bundles them only after `scripts/dev/fetch-qod-node-binaries.sh` (which downloads the
  ones CI built for that commit) or, for the host's platform alone, `QOD_VERSION=BUILD
  ./scripts/run-jar.sh`; without either, its manager boots only with `QOD_NODE_BIN` and says so.
  `scripts/release/refresh-qod-node-binaries.sh` is gone.
- **Intel Macs (osx-x86_64) are no longer supported.** No libquackwire, qod-node or embedded
  Postgres is built for them any more. On an Intel Mac, `qod start`, `qod serve`, `qod fleet join`,
  `scripts/run-jar.sh` and the manager jar refuse at once, before any download, and point to the
  Docker image, which keeps working there; every `qod` command that talks to a manager elsewhere
  keeps working. An x86_64 Python or JVM under Rosetta on Apple Silicon reads as an Intel Mac and is
  told to use an arm64 one.
- **Row policies take PostgreSQL's syntax and are named.** `CREATE ROW POLICY <name> ON
  <table> [FOR ALL | SELECT] TO <role> USING (...)` creates one; `ALTER ROW POLICY <name> ON <table>`
  changes its role or predicate or (`RENAME TO`) its name; `DROP ROW POLICY <name> ON <table>` drops
  it. A name is unique per tenant and table; several policies of one role on one table combine with
  OR. `FOR ROLE` (row and column policies) and `CREATE OR REPLACE ROW POLICY` are refused with a hint;
  column policies take `TO <role>`. Every stored row policy is named `<role>_all` (`_2`, ... on a
  clash). REST, MCP, the manifest and `qod role row-policy` carry `name` and `command`; a manifest
  entry without a name gets one the same way, so older backups import. `FOR INSERT`, `FOR UPDATE`,
  `FOR DELETE` and `WITH CHECK` are parsed and refused until governed writes ship. Liquibase 0062 is
  one way: back up the control-plane database first.

### Added

- **Distributed queries.** A lone `SELECT` over a pool's DuckLake tables can run on several idle
  nodes of the pool at once. The manager asks one node for DuckDB's optimized plan of the statement,
  plans it into stages whose tasks each read a range of a table's files and send each other rows
  node to node over Arrow Flight, and runs it so only when it predicts a gain
  (`QOD_SPLIT_MIN_SECONDS`, `QOD_SPLIT_MIN_GAIN`, learned rates). Every task runs as the caller,
  under the caller's grants and column and row policies, and reads the same DuckLake snapshot; a
  run that fails before its answer's first byte reruns the statement on one node. Off by default,
  per pool: `qod pool set-split --split`, `POST /api/pool/setSplit`, MCP `set_pool_split`, the
  "Distributed queries" box on the console's pool page and pool create form, or `split` on
  `pool/create`; `QOD_SPLIT_ENABLED=false` turns it off on every pool. Settings in the
  `split` (`QOD_SPLIT_*`) and `engine` (`QOD_ENGINE_*`) blocks, metrics `qod_split_*` and
  `qod_engine_*`. Nodes exchange rows on their node port plus one: on a fleet, open it between the
  servers (a worker container publishes both ports); the chart's NetworkPolicies open it between
  node pods; the local runtime leases node ports in pairs. Linux and macOS nodes only: a pool with a
  Windows reader never distributes.
- **Key ranges for distributed queries.** When a large fact table joins a small filtered dimension
  (a date dimension filtered to a year or a quarter, for example), the planner first reads the least
  and the greatest join key the dimension's filter keeps, as the system principal, at the snapshot
  the run reads, within half of `QOD_SPLIT_PLAN_TIMEOUT_MS`. It then reads only the fact's files in
  that range, cuts what remains over the nodes where the plan cuts the fact and has every task keep
  only the rows of the range, so the work no longer lands on the few tasks whose ranges hold the
  filtered dates. `QOD_ENGINE_DIMENSION_MAX_BYTES` (`quack-on-demand.engine.dimensionMaxBytes`,
  default 64 MiB, `0` turns the reads off) bounds the dimension read. A read that fails, is refused
  or takes too long, or a range that would keep the statement from splitting, plans the statement as
  before.
- **Distributed queries read a table once for parts of one statement that read it under other
  predicates, other calls or other columns (shared scans).** The planner decides by cost which
  parts to share. A shared part runs once, in a stage of its own, and every part reads its answer.
- **Window functions and full outer joins split by key.** Distributed queries run a window or an
  aggregate over a full outer join's merged keys where the join ran, hash a join, an aggregate or a
  window on just the keys an operator above partitions on, hash a window whose calls partition
  differently on the keys they share, and price the partial results of an aggregate whose group
  count DuckDB does not know at their expected size, so such partials gather into one task only
  when that is cheaper.
- **How a statement ran, in the console.** A click on a statement in Audit > Statements or Profile >
  Recent statements opens a detail drawer: who ran it, its timings and error, its SQL as sent (a
  "show as sent" box, checked by default, lays it out on several lines when cleared; a copy button)
  and, for a distributed run, its stage graph (each stage's operators, cuts and tasks, the exchanges
  between stages with the bytes they moved) above a node timeline of every task, the two linked by
  selection. Up and Down move through the list, Esc closes. The list keeps each statement on one
  line, with a pill for a distributed run.
  Statement history records the profile of each distributed run (a new `run_profile` column), except
  for a principal holding column or row policies, whose run shape stays withheld, as do the bytes the
  split decision measured (`bytesRead`, one-node rows included): both follow rows the policies hide.
  New routes `GET /api/history/statements/{id}/run` (admins, tenant-scoped) and `GET
  /api/profile/statements/{id}/run` (the caller's own statements), and the commands `qod history run
  <id>` and `qod profile statement-run <id>`.
- **Profile > Recent statements reads statement history**, like the admin list, so every replica answers
  the same list and each row opens its detail; a statement shows there a few seconds after it ran, and
  the list is empty with `QOD_TELEMETRY_STORE=none`. `GET /api/profile/statements` (and MCP `my_usage`)
  now answer the admin list's rows (`username`, `id`, the run fields) instead of the ring's.
- **Row policy names in the console, MCP and CLI.** The role's row-policy section shows name and
  command, and the edit form renames a policy, moves it to another role and changes its predicate.
  `update_row_policy` (MCP) and `qod role row-policy update` take `name` and `role_id` beside the
  predicate.
- **Two HA gauges for the leader duties.** Each replica exports `qod_ha_reconcile_waiting` (1 while
  it leads and the prerequisites of its current term's leader duties, which periodic reconcile
  waits for, have not completed) and `qod_ha_leader_term` (how many times it has won the leader
  lock since it started, 0 while it follows, 1 on a single manager; not comparable across
  replicas), so a reconcile held back after a leader change shows without INFO or WARN logging.
- Signal received.
- **The Nodes page shows nodes busy with a distributed run.** A node running a task of a
  distributed query has no statement of its own in flight, so it looked idle; it now carries a
  "run" badge beside its in-flight count, and a Busy nodes metric counts nodes with a statement in
  flight or a run's task. Each node of a pool response (`GET /api/pool/list` and the pool writes)
  carries `runClaims`, replica-local like the other node metrics.
- **Each node counts the tasks of distributed runs it answered.** A task did not count anywhere,
  so a node that spent a minute on a run's tasks read as having served nothing. Each node of a pool
  response now carries `tasksRun` and `taskTimeMs`, replica-local (a task timed from its send to
  its answer; one that never reached its node, or was interrupted or cancelled, is not counted),
  apart from the statement figures: neither moves
  `totalServed`, QPS, the latency average or percentiles, nor routing, which reads the latency
  average. The Nodes page shows a Tasks column (the count and the average time) and a Tasks run
  metric for the nodes of pools whose split is on, only while `QOD_SPLIT_ENABLED` holds;
  `GET /api/config/client` carries that switch as `splitEnabled`.
- **Verified TLS to Postgres (#362).** `QOD_PG_SSLMODE` and `QOD_PG_SSLROOTCERT` (or libpq's
  `PGSSLMODE` and `PGSSLROOTCERT`) set the TLS mode and the CA bundle of the manager's Postgres
  connections (control plane, migrations, the DuckLake initializer and catalog reader), which the
  JDBC driver never read from the environment, and of its nodes: local nodes get the same values,
  Kubernetes node pods a mounted copy of the bundle. `sslmode=verify-full` with a custom CA, such
  as AWS RDS's, now holds end to end. A custom JDBC URL keeps the TLS parameters it names. Boot
  refuses an unknown mode or a bundle that is not a readable file; unset, nothing changes.

### Changed

- **The console's pages take the whole width beside the sidebar.** They were held to 1280 px and
  centered, which left empty margins on a wide screen while tables and stage graphs scrolled.
  Quick Connect keeps its own 960 px column.
- **HA refuses to boot with `QOD_LEADER_RETRY_SEC` outside 1 to 60 seconds.** The HA lock
  sessions' timeouts are multiples of it (see Fixed), and 0 left them without one.
- **HA needs PostgreSQL 14 or later for the control plane.** The coordinator's heartbeat deadline
  is `idle_session_timeout`, which older servers lack: there the coordinator never connects, no
  replica leads, and one ERROR says so.
- **Quick Connect: pick one of your tokens, or name the new one.** A Token select offers New token
  and your live tokens open to the chosen database and pool (newest first, a read-only one marked
  so). Picking one shows every tool setup with `<YOUR_TOKEN>` in place of its secret, which was
  shown only once, when it was created. A new token is no longer named `<db> · <date>` for you:
  Create token needs a name, and refuses one that any of your listed tokens already holds (ignoring
  case and surrounding spaces, a revoked or expired one included until it is deleted).
- **Distributed queries compress their exchange streams.** `QOD_ENGINE_EXCHANGE_COMPRESSION`
  (`quack-on-demand.engine.exchangeCompression`) is `lz4` by default, `zstd` or `none`; boot refuses
  any other value. A run's profile reports each exchange's bytes on the wire (`wireBytes`, summed over
  every stream, so a partition sent to several nodes counts once per node) beside the bytes its
  producers sent, and the console's stage graph shows both.
- **A distributed join can move its other side by range.** When one side of a join is read in cut
  ranges, the planner may send the other side's rows to the task reading the matching range (a `range`
  exchange, NULL keys going to the first range's task) instead of hashing both sides; the console's
  stage graph labels such an exchange.
- **The planner prices a broadcast against a whole read.** A small table under the broadcast limit is
  either read whole in every task of a join stage or broadcast, whichever costs less, since a stage of
  more tasks than nodes reads a whole table several times per node.
- **ROLLUP, CUBE and GROUPING SETS queries distribute.** A grouping-sets aggregate runs whole in one
  task above a distributed input, or is split at its finest grouping, each task's partial gathered
  into one final task that makes the sets. Since nothing tells the planner how many groups a key
  holds, a split rollup whose partials do not shrink sends nearly all its rows to that one task:
  a run now ends at the first producer answer that takes a gather closing a partial aggregate past
  the most of 1 GiB, eight times the bytes it was planned at and a quarter of the bytes the
  distributed plan reads, logged at WARN, and the statement runs on one node (`gather_overrun`,
  which cools its shape for `QOD_SPLIT_COOLDOWN_MIN`). A gather of a result its producer runs whole
  is never judged.
- Restart every node after upgrading: node protocol 14.
- **The statement history applies its filters with Apply or Enter.** The user and SQL filters
  waited for the Refresh button at the top of the page. The Nodes page links to the statement
  history beside its recent statements, when statement history is on.

### Fixed

- A FlightSQL connection that uses its pre-authentication read budget on refused calls now sends
  HTTP/2 GOAWAY after the server side of the decoded calls finishes. This lets clients reconnect
  after a stale session bearer. A credential check already in progress can still resume reads on
  the original connection.

- Distributed queries retry on one node if an exchanged `INTERVAL` has a time component outside
  Arrow's signed 64-bit nanosecond range. Previously the exchange could silently change its value,
  including intervals inside nested columns.

- **A lone `count(DISTINCT x)` over a join already hashed on `x` is distributed again.** The
  planner reused the join's placement (and over a CTE reference, read the reference hashed), which
  qod-node's stage writer refuses: it accepts such a count only over an exchange at its own input,
  so the statement ran on one node (`writer_refused`). The planner now gives the count an exchange
  of its own, and runs it on one node over a CTE reference. Found by the differential test's new
  non-TPC data set (`EventsData`: a hot key, NULL keys, UUID and case-sensitive VARCHAR joins).
- **An Iceberg source's `credential_chain` secret renews its credentials.** It was created without
  `REFRESH 'auto'`, so a node resolved the AWS credential chain once, at its start, and kept those
  credentials: with temporary credentials (an ECS task role, an instance profile, SSO, a
  `credential_process`) every catalog call and every read of the source failed with "The security
  token included in the request is expired" once they expired, while statements that read no table,
  and the health probe, still passed. The secret now has `REFRESH 'auto'`, as `qod_data_s3` already
  had, so the iceberg and httpfs extensions run the chain again before the credentials expire. Static
  keys (`config`) are unchanged. It applies at each node's next start. On a node with
  `QOD_NODE_ALLOW_LOCAL_FILES=false`, qod-node renews them (next entry).
- **qod-node renews `credential_chain` secrets under the lock-down.** With
  `QOD_NODE_ALLOW_LOCAL_FILES=false` a node's init SQL ends by turning external access off, and the
  aws extension then refuses the credential chain that httpfs and iceberg run to renew a
  `REFRESH 'auto'` secret. They log that only at DEBUG and keep the expired token, so every read of
  `qod_data_s3` and of an Iceberg source with `credential_chain` failed once the node's temporary
  credentials expired, while `SELECT 1` and the health probe still passed. On such a node qod-node now
  renews these secrets itself, 15 min before their credentials expire, and every 4 min when they name
  no expiry, as an EC2 instance profile's do (the AWS SDK drops the expiry the instance metadata
  service sends, and the instance publishes new credentials at least 5 min before the old ones
  expire): it creates each one again in a
  private in-memory database that keeps external access and that no statement reaches, and installs
  the result as a static secret of the same name, type, scope and storage. The private database uses
  a snapshot of the node's startup credential-network settings, including the AWS HTTP transport
  and authenticated proxy, so renewal follows the configured network route. It logs each renewal
  (`refreshed the credentials of secret`) and each failure (`cannot refresh the credentials of
  secret`); a failure keeps the current keys and is retried after a minute. Due secrets resolve
  independently, with one outstanding attempt each, so a slow credential source does not delay
  other secrets' renewals. A source that has not answered within a minute is logged once (`the
  credential chain has not answered within`) and not asked again until it answers: a
  `credential_process` that never exits leaves its secret unrenewed until the node restarts, and
  nothing more is logged when the keys the node holds expire. A statement, or a native front door
  transaction, that started before a renewal keeps reading the keys it started with, so one still
  open when they expire fails its later reads. A node that cannot start
  the renewal (its private database cannot load `aws` or `httpfs`, or such a secret is persistent)
  does not start: qod-node exits 1 with `starting the credential refresh failed`. Nodes with external
  access on are unchanged. It applies at each node's next start.
- **HA: a lost leader no longer keeps the leader lock for hours, and a stuck one stops leading
  (#407).** The coordinator's connection and the pool locks' had no socket timeout and no
  keepalive. After a leader's host or network was lost, Postgres kept its session, with the leader
  and pool locks, until its own TCP keepalive gave up: over two hours with Linux's defaults, or about
  15 minutes once a NOTIFY was in flight, and no replica led meanwhile. A tick whose answer was lost
  waited for ever with the leadership still claimed, so two replicas could both lead. Each lock
  session now sets its own TCP keepalive and `tcp_user_timeout`, so Postgres ends a lost replica's
  session, freeing its locks, 8 HA ticks (`QOD_LEADER_RETRY_SEC`, 3 s by default: 24 s) after it last
  heard from it; every statement on these sessions waits at most 3 ticks for an answer, after which
  the coordinator demotes; and the coordinator's session carries a heartbeat deadline the server
  enforces (`idle_session_timeout`, 8 ticks), so a leader whose connection a proxy holds open
  without forwarding, or whose tick its NOTIFY handlers hold, hands the lead to a standby after 8
  ticks too. A leader stops claiming its term 6 ticks after it sent the last round trip that found
  its lock held, whatever its tick is blocked on, before the server can free the lock. A wait for a
  pool lock is a series of one-tick waits, so another replica's long mutation never times it out. A replica that is up but
  cut off from Postgres now loses its pool locks after 8 ticks too, while a mutation it started may
  still run.
- **A node whose row cannot be written is stopped, so a Kubernetes slot no longer stays empty
  (#409).** When the control plane failed to write a node's row (a brief Postgres outage) after a
  pool create, a scale-up, a resume or a reconcile pass had started its nodes, those nodes kept
  running with no row, and a respawn's or a restart's replacement kept running behind a row that
  still named the node it replaced. Local and fleet nodes healed at their next start, but on
  Kubernetes every later start of the same id conflicted with the leftover pod, so that pool's
  reconcile failed on every pass, holding its lock for the stop timeout (60 s by default) each time,
  until someone deleted the pods by hand. A node is now stopped when its row, or a scale's new
  target, cannot be written, or when its caller is cancelled (a request timeout, a shutdown) while
  nodes start; a row already written stays, and the next reconcile pass starts the missing slots. A
  started node enters the pool cache only once its row is written, and a cancellation that arrives
  once the nodes have started waits for their rows and the cache.
- **A fleet release no longer clears a claim made after it was read.** A node start, the orphan
  release of a leader's discovery and a drain identified a claim by its node id (with the epoch,
  which restarts when a server is removed and joins again), so a release could clear a newer claim
  of the same node, made by another manager or after a re-join, and a start could take a newer
  claim's node for its own. A claim is now its server, its node id and its assignment's random
  token: a start whose claim was replaced fails as a lost claim, and its cleanup releases only its
  own claim. The orphan release judges again at the write whether the claim is still unconfirmed,
  not reported running and not tracked by a node row, so a maintenance or merge node that reports
  `running` meanwhile is kept, and so is a node whose start returned meanwhile: a start writes its
  node row only while its claim holds, under the same server row lock the release takes, and a
  change of a node's max concurrency never inserts a row. A drain marks its server unschedulable
  and releases what it holds in one transaction, so it never releases a claim made after an
  undrain or a node moved to another server. These guarantees hold once every manager runs this
  release and no write of an older one is still in flight: an older manager releases by node id.
  This fix needs no schema change.
- **A fleet start confirms only on a report of its own claim.** A heartbeat checks its node state
  against the server row without a lock, and the store stamps it with its transaction's start, so a
  report about the previous claim of a server could carry a later stamp than a replacement claim and
  confirm it (or fail it) before the server ran the new assignment; the start then returned a node
  that did not accept its token. `qod fleet join` now reports the SHA-256 of its assignment's token
  (`node.tokenSha256`), the manager stores it with the node state and the time of that heartbeat
  (Liquibase `0063`, two new nullable columns of `qodstate_fleet_heartbeat`), and a start waits for
  a report that names its own token, also after a server was removed and joined again with its
  epoch restarted. A report without a digest is judged by time, as before: one from a join process
  of an earlier release, and one that a manager of an earlier release recorded during a rolling
  upgrade (the digest of an earlier report is not read once a later heartbeat replaced its state).
  Upgrade `qod fleet join` with the managers (see Upgrading).
- **A fleet orphan release judges only a report about its own claim.** A new leader's discovery
  released a claim with no node row whenever its server's latest report was not `running`, so a
  late `stopped` about the server's previous claim, or a `none` recorded before the claim, could
  release a maintenance or merge node just claimed there and end its run. A report now counts only
  as one about that claim: a report naming another claim's token keeps the claim, and `none`
  counts only when recorded after the claim. A claim with no node row on a server silent longer
  than the fleet calls a server dead (the larger of `QOD_FLEET_HEARTBEAT_TIMEOUT_SEC` and
  `QOD_FLEET_REASSIGN_AFTER_SEC`, the threshold at which reconcile moves a dead server's nodes;
  never with `QOD_FLEET_REASSIGN_AFTER_SEC=-1`) is released whatever its last report, a running
  maintenance or merge node's included, so a server silent since before the claim no longer holds
  it for good. A server whose `qod fleet join` predates this release sends no token digest, so its
  reports are still judged by their state alone.
- **An HA manager that becomes leader after its boot now reconciles and runs the leader duties.** A
  manager that booted as a follower never ran a reconcile pass or the leader duties after it won the
  advisory lock (`ha: acquired leadership`), so after a rolling manager restart a node whose fleet
  server then stopped stayed on that server, with `pending` 0, until `POST /api/node/restart`. A
  manager that won the lock during its own boot logged `ha: booting as follower` and ran the leader
  duties on every HA refresh tick. Every HA replica now serves before it runs the leader duties, and
  the leader runs them once each time it wins the lock (also when it wins it back after a demotion),
  at once: winning the lock wakes the HA refresh loop, so a promotion no longer waits for the next
  refresh tick (`QOD_TOPOLOGY_REFRESH_SEC`), which retries what the term has not completed: a failed
  tick resumes at the first of bootstrap, restore, provisioning and the plan of the DuckLake inits
  that has not completed, so it no longer runs the demo bootstrap again; once those completed, a
  failed later step makes the next tick run every later step again. A replica whose boot tick wins
  the lock logs `ha: leading at boot; leader duties run once REST is up` and runs them as soon as
  REST is up. Periodic reconcile waits for bootstrap, a complete restore, provisioning and the plan
  of the term's DuckLake inits; with `QOD_RECONCILE_INTERVAL_SEC=0` a term's only reconcile is the
  leader duty's, which runs after the DuckLake inits and discovery and so waits for them. While
  those steps fail, the first failed tick of a term logs an ERROR naming the step and the term (`ha:
  reconcile waits in term N: ...`), each later one the same line as a WARN, every 10 consecutive
  failures (about 5 minutes) an ERROR (`ha: reconcile stalled in term N: ...`), and the tick that
  completes them an INFO (`ha: reconcile open in term N after K failed ticks of the leader duties`).
  A manager that loses the lock stops reconciling and starts no further leader duty, with an INFO
  (`ha: term N ended while its leader duties ran; ...`): a duty already running, a reconcile pass
  included, finishes, and the DuckLake init pass stops before its next database, or before an init
  it was about to start (that database stays planned for the next term), with an INFO of its own.
  The demo bootstrap (`QOD_BOOTSTRAP_YAML`), one of the leader duties, skips a store that holds
  a tenant without waiting for any lock, and imports into an empty one in a transaction that keeps
  other tenants from being created, so a leader that runs it on promotion never imports over tenants
  another replica creates meanwhile. It waits at most 5 seconds for tenant writes in progress; past
  that the duty fails and is retried on the next tick, with the logs above.
- **A slow catalog no longer holds back every pool after a leader change.** A new leader ran the
  DuckLake init of every database, one after the other, before its first reconcile, and again at
  every new term, so one slow or unreachable catalog kept the dead nodes of every database from
  being respawned. The inits now run after the term's reconcile opens, one database at a time, and
  reconcile holds back only the pools of the databases whose init the term has not attempted yet
  (INFO `reconcile: holding N pool(s) of tenant-db '<db>' until its DuckLake init has run`),
  releasing each database's pools once its init ran, failed or timed out. The inits still run one at
  a time, so a slow catalog holds back its own pools and those of the databases planned after it
  until its init ends. An init that ends after its database's row changed (a new data path, say)
  records nothing, neither success nor failure: the database's pools stay held and the same pass
  attempts an init of the current configuration. A retry of an init that timed out or failed, run
  before each reconcile pass, holds its database's pools while it runs, and one that ends after the
  row changed runs again at once with the current configuration, so the pools are released only once
  an init of it has run; a database deleted, or blocked for a local data path, is no longer retried.
  The retry checks before each attempt, again once no other init of the database runs and again
  right before its init, that the replica still leads; otherwise it runs nothing and leaves the
  database owed for the next tick it leads: any hold already placed stays, one this round placed just
  before that last check included, its pools held, and so does its pending mark or failure. A term's pass that finds a retry an earlier term started running for a
  database does not wait for it: it leaves the database to that retry and holds its pools until a
  retry has initialized its current configuration, so a planned init never ends a running retry's
  hold. This hold orders an init of a database's
  current configuration before the heal of its pools. It does not cover a row edited while a
  reconcile pass has already chosen the pools it starts, nor a row edited while no init of it runs:
  such a row (`database/update` runs no init) is still initialized only at the next term, unless it
  holds a pending mark, a failure whose delay has passed or an outstanding retry hold: the next
  retry, before a reconcile pass, runs it with its current configuration. A catalog this manager process
  already initialized, whose row has not changed and whose last init succeeded, is not initialized
  again at each new term; a new or changed row, or one whose init failed, timed out or was refused,
  is. A catalog changed outside QoD while its row stays the same is initialized again only once the
  manager restarts.
- **The DuckLake init no longer waits without bound on a held init lock or an unreachable catalog
  server.** The init lock (`qod-ducklake-init:<db>`) had no lock timeout, so a node spawning against
  the catalog or another manager's init held the init as long as it ran. The init now waits at most
  5 seconds for that lock, as for the catalog's table locks, and is retried later. Every connection
  it opens to the catalog's server has a 10 second connect timeout and TCP keepalive, and its JDBC
  connections a 20 second login and a 60 second answer timeout, so an unreachable server, or one
  that stops answering those connections, fails the init, which is retried, instead of holding it.
  The ATTACH's own connection has no answer timeout: a server that stays reachable but never answers
  one of its statements still holds the init, and with it the leader's later duties; during a
  `database/create` it also holds every restore on that replica, which keeps the leader's reconcile
  closed.
- **A new leader's reconcile is no longer held back by local writes.** A restore of the caches was
  skipped whenever local writes held the lock it needs for 5 seconds, and the term's reconcile
  waited for a complete restore, so a steady stream of overlapping writes on the leader kept
  reconcile closed for every database. A restore waiting for the lock now holds new local writes on
  that replica back until it has run: it waits at most 5 seconds for the lock, and once it holds it,
  those writes also wait while it reads the store and refreshes the caches. Once a restore times out
  behind a long write (a slow database create), that hold is lifted until the writes admitted before
  that first timeout have ended, so other writes go on; a restore that times out again meanwhile
  keeps that first point, so a chain of long writes cannot keep the hold lifted. A restore that read
  the store after the term's bootstrap step now counts for the term, whatever ran it (a NOTIFY, a
  snapshot refresh). A restore owed after a timeout runs at a write's end only when no other write
  holds the lock, so it no longer makes an unrelated request wait up to 5 seconds.
- **A fleet node whose row write is refused leaves the pool at once.** When a node's claim was
  released between its start and its row write (a drain, an orphan release), the node got no row
  but stayed in a single manager's pool cache, and the create, scale-up or resume that started it
  listed it, until a later pass replaced it. Such a node now leaves the pool cache and the health
  tracker at once, a create, scale-up or resume answers only the nodes it recorded, and the next
  reconcile pass starts the slot again.
- **A fleet node restart whose replacement loses its claim answers `503 claim_lost`.** `qod node
  restart` (`POST /api/node/restart`, MCP `restart_node`) reported success when the replacement's
  server was drained, or its claim released, between its start and its row write: the restart
  cleared the node's quarantine and the pool listed a node no server ran. It now answers `503
  claim_lost` (retryable, audited as an error): the node is stopped, its row and any quarantine are
  kept for now, and reconcile starts it again; retry the restart.
- **A node's max concurrency set during a restart, a respawn or a scale is no longer lost.** `qod
  node set-max-concurrent` (`POST /api/node/setMaxConcurrent`, MCP `set_node_max_concurrent`) could
  land while a restart or a respawn started the node's replacement and be overwritten, or leave the
  node row and the cap routing uses disagreeing, and it answered success for a node with no row. It
  now takes the pool's lock, so it waits for whatever holds that lock (a create, scale, restart,
  reconcile pass, suspend or delete in progress; a node start alone takes up to the node startup
  timeout) and applies to the node the pool then holds, and it answers `404
  not_found`, changing nothing, for a node with no row yet. A restart's replacement takes the max
  concurrency of the node's row, and a scale or a pool delete acts on the pool as it finds it once
  it holds the lock.
- **A pool delete or scale on an HA replica whose cache is behind no longer misses a peer's nodes.**
  Both acted on the nodes in the serving replica's cache. After another replica scaled the pool up,
  and before its change reached this one, a delete or a scale to zero there stopped only the nodes
  it knew of. A delete then removed the other node's row but left the node running (on a fleet,
  holding its server assignment), with nothing left to find it; a scale to zero left it running with
  its row, and reconcile does not stop a node over the target. A scale-up there numbered its new
  nodes from its own count and started a node over one already running, on a fleet taking over its
  server claim.
  Both now act on the pool's node rows read under the pool's lock: a delete stops every node a row
  names before it deletes the rows, and a scale counts and numbers the nodes by those rows. A
  scale-down selects the nodes with the highest numbers for removal (it selected the last name in
  text order, so a pool of ten nodes scaled to nine lost `-9` and kept `-10`).
- **A scale on an HA replica whose cache is behind keeps the target it is asked for and the flags
  another replica wrote.** A scale compared the target asked for with the serving replica's cached
  one and wrote the target over its cached pool row. After another replica scaled a fleet pool up to
  slots still waiting for a server, a scale back to the old target there answered success and wrote
  nothing, so the extra node started once a server joined; a scale there also wrote back a pool
  disable it had not seen, and started nodes for a pool another replica had suspended. A scale now
  reads the pool's stored row under the pool's lock, compares and persists the target against it
  (also when no node moves) and keeps every other field of it except its cohorts, which a scale
  clears when it writes the target, and refuses a pool stored as
  suspended (`409 pool_suspended`, as for a pool the replica already knows is suspended); a stop of
  such a pool stops it as a suspended pool.
- **A statement routed to a dead server's address fails over within 5 s.** A connect to a node had no
  bound, so a statement sent to the address of a server that died waited for the kernel's connect
  retries (about 75 to 140 s) before it failed as not sent and the router retried it on another
  node. A connect now fails after 5 s (`QuackProtocol.NodeConnectTimeout`), on the manager's node
  client and on the native front door's. The manager's node client now speaks HTTP/1.1 only, as the
  front door's already did.
- **A follower routes to a node a peer moved once it has checked the new process** (#429). After the
  leader restarted the nodes of a dead fleet server on other servers, a follower kept their old
  health and probed them one after the other, each ping to a dead address waiting for the kernel's
  connect retries, so the nodes stayed unhealthy there for minutes. Each replica now keeps the
  health it measured with the node process it measured it on. A node a peer restarted under the
  same id (another host, port or process) reads as `not_checked`, out of routing, until this
  replica's probe asks the new process, within a fraction of a second. A late answer from the old
  address is dropped, a statement's outcome on one process never changes another's health, and an
  operator quarantine and the node's load counters are kept. Each request of the health loop (the
  probe, its canary, its `enable_external_access` read and the reads after a healthy probe) is
  bounded by the node lease (`QOD_QUACK_NODE_LEASE_SEC`, 30 s by default), and a tick that fails no
  longer ends the loop.
- **A node takes statements only once its manager has checked it, and a slow node no longer delays
  the other nodes' checks.** A node just started, adopted at boot or restarted by a peer was
  routable from its start, before any health check, so until the next tick of the health loop a
  statement could reach a node whose process did not listen yet, or one that runs without
  enforcement. Each replica now keeps a node out of routing (`not_checked`) until its own probe has
  answered for the node's process, and checks such a node within a quarter of a second rather than
  at the next tick. A statement sent meanwhile to a pool with no other node for it waits for that
  check, up to `PROXY_RESUME_HOLD_TIMEOUT_SEC`, rather than fail. The health loop checks nodes in
  parallel, at most 32 at once and one check per node process at a time, so a node that answers
  slowly no longer holds the others' checks back; every request of a check, the federated catalog
  attach check included, is bounded by the node lease over its whole answer (a node that sent the
  start of an answer and then stalled held its check for as long as the connection stayed up), and a
  probe loop that stops is started again. An answer about a node's old process that arrives after its
  new process was checked is dropped, so it can no longer take the node out of routing again, and it
  publishes no engine or authorization counters under the node's id. A node process now enters
  routing only once its manager has seen it refuse a statement that carries no session handle: an
  inconclusive check of that (a timeout, a 5xx) used to admit a new process, and now keeps it out
  and checks it again; once seen, such a check no longer takes the node out. A node seen running such
  a statement stays out of routing until a check sees it refuse one again: a statement it served
  successfully meanwhile used to put it back. A statement also waits for a node's first check when
  every checked node is at capacity, rather than be refused, except one its transaction pins to a
  node, which goes there at once.
- **The control plane runs at READ COMMITTED whatever the server's default** (#416). Its pools
  and the connections it opens for rows took the server's `default_transaction_isolation`, so on a
  Postgres set to REPEATABLE READ or SERIALIZABLE, concurrent writes the code expects to wait for
  each other (fleet claims, upserts two replicas race, the lockout counter) could fail with a
  serialization error, failing the request or the reconcile pass. Every control-plane pool and
  every connection it opens to read or write rows now pins READ COMMITTED.
- **A kill no longer commits the write it stops.** A client's write (stamped by default,
  `QOD_STAMP_WRITES`), a table restore and an undrop commit when their result is read. A kill that
  landed after the node had answered, while that result was still open (`POST
  /api/statement/kill`, or the kill that revoking a personal access token runs), closed the result,
  and the close sent the COMMIT: the statement was reported killed while the write landed. The
  kill now drops the COMMIT, so the write rolls back with its connection.
- **A stopping manager waits for its running statements again** (#413). The drain's deadline was
  set when the manager booted, so a manager up longer than `QOD_DRAIN_TIMEOUT_SEC` (60 s), the
  usual case at a rolling update, cut its running FlightSQL statements off at once on SIGTERM. It
  now waits up to `QOD_DRAIN_TIMEOUT_SEC` from the signal.
- **An HA leader that is stopping hands over leadership before it drains** (#414). It held the
  leader lock until its whole shutdown ended, so no replica ran reconcile or the other leader
  duties meanwhile. It now releases the lock as soon as its duties stop, and another replica takes
  over within one HA tick (`QOD_LEADER_RETRY_SEC`, 3 s) while it finishes its own statements.
- **A manager whose FlightSQL edge or Quack front door cannot start exits** (#406). It logged one
  ERROR and stayed up with REST answering, `/health` and `/ready` at 200, so no probe restarted it;
  under HA it also kept the leader lock its boot had won, and no replica ran reconcile,
  maintenance, autoscale, hibernation or the sweeps until it was killed. It now releases the leader
  lock, stops the nodes it started on the local runtime and exits non-zero, so another replica
  leads within one HA tick and Kubernetes restarts the pod.
- **The Helm chart's NetworkPolicies let the manager reach its node pods** (#419). With
  `networkPolicy.enabled`, both policies opened TCP 21900-22500, the local backend's node ports,
  while node pods listen on 8080, so no pool became ready. They now open `quackNode.port` (new,
  default 8080), which the chart also passes to the manager as `QOD_K8S_QUACK_PORT`.
  `networkPolicy.nodePortRange` is removed and refused at render, as is `env.QOD_K8S_QUACK_PORT`:
  drop the range from your values, and set `quackNode.port` instead of the env.
  `scripts/ci/chart-checks.sh` (workflow `helm chart`) checks the rendered ports.
- **FlightSQL answers ENUM columns** (#420). DuckDB exports an ENUM as a dictionary-encoded Arrow
  column, and the edge started its stream without the dictionaries, so any FlightSQL query
  returning one failed with an internal error (a `NullPointerException` in the manager log). The
  edge now sends ENUM values as text, at any depth (inside a LIST or a STRUCT too), and announces
  them as `VARCHAR` in the statement's schema, since the Arrow Flight SQL JDBC driver reads no
  dictionary and would show the indexes (`2` for `'happy'`). Such a column carries the Flight SQL
  type name `ENUM`, which the JDBC driver shows as `TYPE_NAME` in `DatabaseMetaData.getColumns`
  (its result-set metadata says `VARCHAR`, from the Arrow type alone). The readers that wrap a
  node's result also answer dictionary lookups now, which the REST data edge's encoder of an ENUM
  needed too.
- **The macOS natives run on macOS 11.0 and later.** qod-node and libquackwire took the macOS of
  the machine that built them: on Apple Silicon 0.15.0 to 0.16.1 required macOS 26 (most earlier
  releases 15 or 26), on Intel macOS 15, so on an earlier macOS libquackwire could not load and the
  manager refused to boot. Both natives now build for macOS 11.0, the minimum of the libduckdb they
  load and of the Temurin 25 runtime the CLI provisions (`native/cmake/macos-deployment-target.cmake`),
  and the release gate refuses a macOS binary that needs a newer one
  (`scripts/release/macos-floor.sh`). `qod serve --demo --s3` on Apple Silicon needs macOS 13, the
  minimum of the SeaweedFS it runs.

### Contributors

Thanks to the external contributors whose work ships in this release:

- [@mattgiles](https://github.com/mattgiles) (#362)
- [@danielzurawski](https://github.com/danielzurawski) (#403, #430, #458)
- [@chriz-hoepfner](https://github.com/chriz-hoepfner) (#448, #449)

## 0.16.1

### Upgrading

- **Restart every node after upgrading: this release speaks node protocol 11** (session handle
  version 9). A node an earlier release started refuses this manager's handles, the health probe's
  included, so it is never routed to until it restarts; on Kubernetes pull this release's node
  image, and fleet servers need this release's `qod fleet join`. Only a protocol 11 node refuses a
  tenant's read of a table's `filename` column and keeps file names out of EXPLAIN ANALYZE (see
  Security), which is why an older one may not serve.

### Added

- **Quick Connect in the admin console.** A tenant admin or a tenant user finds Quick Connect
  (`/ui/connect`) at the top of the sidebar and lands there after signing in: pick a database (each
  shown with its table count) and one of its pools, choose Read only or Read and write, create one
  personal access token scoped to that database (90 days, never with the creator's admin
  standing), and copy the finished setup of any tool
  (the MCP clients, Python, DBeaver/JDBC, dbt, the qod CLI) for the chosen pool. A "Manage access
  tokens" link opens Profile > Access tokens. Superusers and staff do not see it and keep their
  landing. Branch databases are not offered.
- **Copy icons on tokens and tool setups.** Quick Connect's new token has a copy icon on the right
  of its field, and every tool setup, there and on Profile > Access tokens, has one in its top-right
  corner; it turns to a check mark once copied. Quick Connect's "Copy your token now" warning is no
  longer shown as a green success notice.
- **`GET /api/profile/databases`** (`qod profile databases`): the databases a caller may connect
  to, those of the pools `/api/profile/pools` lists, each with its table count, on the profile
  allowlist so a tenant user can read it. `/api/database/list` entries carry `branchOf` (the
  parent's id) on a branch.
- **Module console links can sit under the Audit group.** `ConsoleLink` takes a `group`
  (`ConsoleLinkGroup.Top`, the default: the top of the sidebar as before; or
  `ConsoleLinkGroup.Audit`: inside the Audit group, after its own entries, for the audiences that
  see Audit). `GET /api/config/client` carries it on each `consoleLinks` entry (`group`: `top` or
  `audit`), and the link panel opens a grouped link like a top one. A hosted product can list its
  Billing page beside Statements and Usage.

### Changed

- **Under a column or a row policy, MCP shows a member the author and message of their own commits only**
  (#314). In `table_history` and `list_snapshots`, a member holding either policy now gets
  `author` and `commitMessage` as null on every commit but their own, one stamped exactly
  `tenant:<tenant id>/user:<user name>` (case included); a commit with no author counts as not
  their own. The snapshot id, date and kind of change stay. `list_snapshots` still nulls the
  message of their own commit when the snapshot also touched a table they cannot read or has a
  change that names no table. `list_snapshots` also leaves out of `tags`, for such a member, every
  tag whose `createdBy` is set and is not exactly their user name: only a branch merge sets it, and
  the tag's `merge-<branch>-<id>` name with its creator would give back the message and author. The
  snapshot stays listed. Tags with no `createdBy`, such as those created by hand, stay, name
  included. Members holding no policy, admins and superusers see what they saw, and counts and
  table filtering are unchanged. The REST catalog endpoints and the `iceberg` arguments are
  unchanged.

### Security

- **The operator's managed bucket is no longer shown to tenants.** With managed storage on, a caller
  who is not a superuser (a tenant admin, a tenant user, their tokens, MCP) reads
  `s3://<display bucket>/<tenant>_<name>-<id8>/` where the real bucket or endpoint would appear:
  database, pool and catalog answers, and error texts (statement history, maintenance runs, branch
  merges, restarts, SQL errors on FlightSQL, the native Quack front door, REST and MCP). A managed
  database's `objectStore` comes back empty (it carried the operator's endpoint and access key id).
  What a tenant wrote is not rewritten: query results (`run_sql`, previews), the SQL text in
  statement history, an initSql a tenant wrote, and the part of an error that echoes the caller's
  own statement or request read as written, so the answer to a correct guess of the bucket or
  endpoint is the same as to a wrong one. A tenant's own bucket, endpoint or URL on the same
  provider reads as written. A tenant admin who sends a shown value back keeps the stored one, and
  a value that newly names the display bucket is refused with `400 masked_location`. qod-node now
  refuses a tenant's statement that uses a table's `filename` virtual column (each row's data file
  URL) anywhere in its plan, correlated subqueries, LATERAL and `unnest` included; an UPDATE,
  DELETE or MERGE that uses it only as DuckLake's row id runs. EXPLAIN ANALYZE still runs for a
  tenant, without the scans' file names (`Filename(s)`). DuckLake's metadata tables,
  `ducklake_list_files`, `duckdb_secrets()`, `duckdb_databases()` and `current_setting()` were
  already superuser-only. The display name is the new `managedObjectStore.displayBucket`
  (`QOD_MANAGED_STORE_DISPLAY_BUCKET`, default `managed-storage`), which must be an S3 bucket name
  other than the managed bucket: the manager refuses to start otherwise. The mask hides where the
  data is; it does not keep a guessable name secret from a tenant whose statements reach that
  bucket, since the object store's own answer differs. Use a bucket name and endpoint host with a
  random part when that matters. Superusers see the real values.

## 0.16.0

### Upgrading

- **A credential that starts with `qod_pat_` is always read as a personal access token** on
  FlightSQL and the Quack front door, as the bearer or as the Basic password: it is never tried as
  a password or handed to the bearer chain. A user whose password starts with `qod_pat_` must
  change it to connect there. The Quack front door accepts no token, so it refuses such a
  credential.

- **Restart every node after upgrading.** The nested-schema refusals and the remote path rule below
  apply only to a node started by this release.

- **The REST data edge now answers 429 on its own.** A client that fails authentication more than
  20 times within 60 s is refused for 5 minutes (`429 too_many_auth_failures`, valid tokens
  included), and each user holds at most 4 requests in flight across all their tokens
  (`429 too_many_requests`). Behind a reverse proxy or load balancer, set
  `QOD_DATA_EDGE_TRUSTED_PROXIES` (Helm: `dataEdge.trustedProxies`) to its CIDRs and have it send
  `X-Forwarded-For`: until then the edge sees every client as the proxy, so one client's bad
  tokens block all of them. A client that runs more than 4 requests at once needs
  `QOD_DATA_EDGE_MAX_CONCURRENT_PER_USER` raised. Blocks are audited as the new action
  `auth.rest.throttled` (origin `rest-data`). A JWT bearer on the edge used to be a `401`; a JWT of
  the path tenant's own OIDC provider is now accepted (starlake-ai/qod#120).

### Added

- **The REST data edge accepts the tenant's own OIDC tokens** (starlake-ai/qod#120, slice 2).
  Besides a PAT, `Authorization: Bearer` on `/data/v1` takes a JWT of the PATH tenant's own OIDC
  provider (`qod tenant set-auth`): an ID token, or an access token whose audience is the tenant's
  client id, verified by that tenant's provider alone (issuer, audience, signature, expiry; the
  manager-wide providers are never asked, and a tenant without a provider of its own answers
  `401`). The token must carry `exp` and name a user a row may bind (a name taken from an `email`
  claim counts only when the provider marks it verified), and that user must exist and be enabled
  in the tenant; a tenant-less superuser row of that name is never matched. Its role and group
  claims widen the user's grants by name, as a FlightSQL bearer's do, and it carries no token
  restriction. A bearer starting `qod_pat_` is always read as a PAT, and an unsigned JWT is never
  verified. A disabled tenant's JWTs get `401`. A JWT its provider cannot judge right now (its key
  set unreachable or malformed) is a retryable `503 auth_unavailable` with `Retry-After`, never the
  `401`, and the failed-authentication throttle does not count it; so is a JWT arriving while
  `QOD_DATA_EDGE_MAX_OIDC_VERIFICATIONS_PER_TENANT` (16, capped at
  `QOD_DATA_EDGE_MAX_CONCURRENT_REQUESTS`; Helm `dataEdge.maxOidcVerificationsPerTenant`) of the
  tenant's tokens are being verified, so a slow or hanging identity provider holds at most that
  many of the edge's requests. The OpenAPI document gains the `restEdgeOidc` scheme next to
  `restEdgePat`.

- **`/rows` streams Arrow IPC and Parquet** (starlake-ai/qod#120, slice 2). `format=arrow`
  (`application/vnd.apache.arrow.stream`) and `format=parquet` (`application/vnd.apache.parquet`,
  not offered on a Windows manager) are written as the node delivers its batches, chunked, with
  bounded memory; the listings and the table detail stay JSON or CSV (`406` otherwise). A streamed
  answer carries `X-QoD-Limit` up front, the effective row limit (a page holding that many rows may
  continue: ask again with `offset`), and `X-QoD-Content-Range` (the range a buffered page sends as
  `Content-Range`, which HTTP forbids in a trailer) / `X-QoD-Truncated` as HTTP trailers, which
  many clients and proxies drop. A stream that reaches `QOD_DATA_EDGE_MAX_RESPONSE_BYTES` with
  rows left is aborted (no terminating chunk), never ended as a whole page; a page over the cap
  before its first byte is `400 invalid_parameter` on `limit`. `QOD_DATA_EDGE_MAX_STREAM_SEC` (600 s,
  at least `QOD_DATA_EDGE_STMT_TIMEOUT_SEC`) bounds a streamed answer from its result's arrival: a
  first batch still missing then is a `504`, a body still being written is aborted; the statement
  timeout and a token's `stmtTimeoutMs` bound the wait for the result, not the stream, as on
  FlightSQL. An admin kill or a token revocation between two batches aborts the stream too, never
  ends it as a whole page. Parquet is written by an in-process DuckDB (64 MB outside the heap, no
  spilling to disk, external access off) into a pipe, at
  most `QOD_DATA_EDGE_MAX_CONCURRENT_PARQUET` (2) at once and one per user (`429
  too_many_requests`). A streamed Arrow page holds the same share of the page budget as a buffered
  one until its body ends; a Parquet page, whose rows are written off-heap, 192 KiB.

- **CORS on the REST data edge** (starlake-ai/qod#120, slice 2). `QOD_DATA_EDGE_CORS_ALLOWED_ORIGINS`
  (exact `scheme://host[:port]` origins or `*`; empty, the default, keeps CORS off) answers
  browser preflights (`204`, `GET` with `Authorization` and `Accept`) and adds
  `Access-Control-Allow-Origin`, the exposed headers (`X-QoD-Snapshot`, `X-QoD-Truncated`,
  `X-QoD-Limit`, `Content-Range`, `X-Request-Id`, `Retry-After`) and `Vary: Origin` to every edge
  answer, errors included (a preflight's also varies on `Access-Control-Request-Method` and
  `Access-Control-Request-Headers`). A client blocked by the failed-authentication throttle gets
  `429` on its preflight too, which a browser reports as a CORS failure. Credentials are never allowed. Only `/data/` answers carry CORS
  headers; the admin API, `/mcp` and the console are untouched. Boot refuses a malformed origin or
  `*` mixed with origins.

- **Prometheus meters for the REST data edge** (starlake-ai/qod#120, slice 2):
  `qod_data_edge_requests_total{route,format,status}`, `qod_data_edge_request_seconds{route,format}`
  (to the end of a streamed body), `qod_data_edge_rejections_total{reason}` (`edge_busy`,
  `auth_failures`, `user_cap`, `parquet_cap`, `oidc_busy`, `auth_unavailable`) and
  `qod_data_edge_stream_aborts_total{route,format}`,
  every label from a fixed vocabulary (no tenant, path or principal).

- **A failed-authentication throttle and a per-user cap on the REST data edge** (starlake-ai/qod#120,
  slice 2). A client failing authentication with a PAT or a JWT (a `401`, or the `403` of a token for another tenant
  or without `rest`; a request with no token is refused but not counted) more than `QOD_DATA_EDGE_AUTH_FAILURES_PER_WINDOW` (20) times within
  `QOD_DATA_EDGE_AUTH_WINDOW_SEC` (60 s) is answered `429 too_many_auth_failures` with
  `Retry-After` on every request for `QOD_DATA_EDGE_AUTH_BLOCK_SEC` (300 s), ahead of the CORS
  preflight, the gates and any credential lookup; a success resets nothing, the account lockout is
  never fed, and at most `QOD_DATA_EDGE_AUTH_THROTTLE_MAX_ENTRIES` (100000) client keys are kept
  (`QOD_DATA_EDGE_AUTH_FAILURES_PER_WINDOW` is at most 10000).
  The client key is the TCP peer, or, from a peer in `QOD_DATA_EDGE_TRUSTED_PROXIES` (CIDRs),
  the right-most untrusted `X-Forwarded-For` hop; IPv6 is keyed per /64. List only the proxies'
  own addresses there: a client inside a trusted range writes the left-most hop, which becomes its
  key when every hop is trusted, and boot refuses a /0 range (`0.0.0.0/0`, `::/0`). While the edge is on and the list is empty, boot prints a warning
  on stderr, and the first request carrying `X-Forwarded-For` from a peer outside the list prints
  one more. Each user (all their
  tokens together) holds at most `QOD_DATA_EDGE_MAX_CONCURRENT_PER_USER` (4, at most
  `QOD_DATA_EDGE_MAX_CONCURRENT_REQUESTS`) requests in flight, each until the node work it started
  has ended (a statement past its `504`, a streamed body), `429 too_many_requests` with
  `Retry-After: 1` past it; a full edge stays `503 edge_busy`. Both are per replica. The Helm chart
  gains `dataEdge.corsAllowedOrigins`, `trustedProxies`, `authThrottle.*`, `maxConcurrentPerUser`,
  `maxOidcVerificationsPerTenant`, `maxConcurrentParquet`, `maxStreamSec`, `defaultLimit`, `maxRows`,
  `maxResponseBytes`, `stmtTimeoutSec` and `maxConcurrentRequests`, empty by default (the manager's defaults apply), and
  the README's nginx example passes `X-Forwarded-For`, `OPTIONS` for CORS and a read timeout
  sized for streams.

- **Azure Blob / ADLS Gen2 through the instance's identity.** An `az://`, `azure://` or `abfss://`
  data path can sign with no account key: set `QOD_AZURE_CREDENTIAL_CHAIN` (the azure extension's
  chain, `;`-separated `cli`, `managed_identity`, `workload_identity`, `env`, `default`;
  `workload_identity` when it is empty and `QOD_AZURE_ACCOUNT_NAME` is set) or
  `QOD_AZURE_ACCOUNT_NAME`, and every node whose database has no keys of its own signs the data
  path with `PROVIDER credential_chain`, scoped to that path and its branches. The manager signs
  nothing: its DuckLake init reads no data file. On AKS, `QOD_K8S_AZURE_WORKLOAD_IDENTITY=true`
  (chart: `azure.workloadIdentity.enabled`) labels the node pods that sign through the chain for the
  workload identity webhook; the chart's README walks through the identity, the federated credential
  and the known limits. Opt-in: with neither variable set, nothing changes. A
  `QOD_AZURE_CONNECTION_STRING` still wins, and a database with its own keys signs with those. Boot
  refuses a chain outside those tokens, an account name that is not 3 to 24 lowercase letters or
  digits, and a default data path that names no storage account (`az://<container>/`) while the
  chain has no account; such a database is refused at create (`400 azure_account_required`) and
  blocked at boot, as the azure extension would otherwise invalidate a node's DuckDB at its first
  read. The manager and node images now ship the azure extension, which a node pod's read-only
  root filesystem could not download at start.

- **Modules can link the admin console to their own pages.** `ManagerModule.consoleLinks` (empty
  by default) lists `ConsoleLink(id, label, href, audience)`: the console shows each link at the
  top of its sidebar to its audience (`Tenant`, a tenant's admins and users; `Staff`, platform
  staff and superusers; or `Everyone`) and shows its page in a panel inside the console (the sidebar
  kept). Boot refuses a link whose id
  is not `[a-z0-9-]+` or is declared twice by its module, whose label is blank, or whose `href` is
  not an origin-relative path under one of the module's own static mounts (the root mount
  included). The links reach the console through `GET /api/config/client` (`consoleLinks`, each
  `{module, id, label, href, audience}`), which needs no credential: they are navigation only, and
  the page behind each one checks its own access. A hosted portal can now be reached from the
  console it opens.

- **Personal access tokens work on FlightSQL.** JDBC (`token=<pat>`), ADBC and dbt-qod
  (`username: token`, `password: <pat>`) and `qod sql` (`QOD_TOKEN`) can connect with a tenant user's
  token. The token's databases, pools, roles, read-only ceiling, branch-only rule and expiry apply;
  revoking it ends its open FlightSQL sessions. As on REST and MCP, a token session never uses the
  admin SQL dialect (`CREATE USER`, `GRANT`, `UNDROP TABLE`, ...), so a token, a tenant admin's
  included, cannot manage users, roles or grants over FlightSQL. A token restricted to MCP tools, a
  row cap or a statement timeout is refused on FlightSQL, and so is a superuser's or staff member's
  token.

### Changed

- **The console sidebar is simpler.** The Catalog entry is gone (the catalog stays inside
  Databases, and its links still work), and so is the Starlake Workbench link. "Settings" is now
  "Profile", with one entry per Profile section (Account, Change password, Access tokens, S3
  credentials, Recover tables, Usage, Recent statements), each at `/ui/settings/profile/<section>`
  and shown on its own; staff see Account, Change password and Access tokens, superusers no Recover
  tables. `/ui/settings/profile` opens Account. Config, Security audit and Staff stay in the group
  for superusers. Under Tenant, "Auth Provider" is now "Authentication" and "Access Control" is
  "Authorization" (their addresses are unchanged).

### Fixed

- **Iceberg and MySQL sources work on the Kubernetes node image and the one image.** Neither image
  pre-installed `iceberg` or `mysql`, nor the node image `avro`, so a node downloaded them at start,
  which fails on a read-only root filesystem (every Kubernetes node pod has one) or with no outbound
  network: every such node logged a failed `INSTALL avro`, and an `iceberg_rest` or `mysql` source
  did not attach. Both images now pre-install all three, and the build fails when one is missing.

- **A Kubernetes node pod deleted on its own comes back.** A `kubectl delete pod`, an eviction or a
  node drain leaves the pod's Service, and the respawn rewrote that Service with an update the
  chart's Role does not grant (it grants `patch`), so every respawn failed and rolled its new pod
  back: the pool stayed without that node until `POST /api/node/restart`. The respawn now patches
  the Service. A pool whose respawn fails no longer stops reconcile for the other pools, and at boot
  no longer stops the manager, which crash-looped once such a pod was gone; the failure is logged at
  ERROR, once while it repeats, and retried every pass.

- **qod-node refuses history reads and drops that reach a nested schema.** QoD does not support
  nested schemas (DuckDB 2.0 and DuckLake 1.1), and the node already refused every statement on an
  entry of one. It now also refuses a read of a nested schema's table at a snapshot before the table
  was dropped or replaced (an `AT` read, or DuckLake's change feed), and, for every principal, a
  `DROP SCHEMA` of a schema that holds nested schemas, whose `CASCADE` would drop them too. No
  statement sent through QoD creates a nested schema; one can still exist in a catalog that another
  DuckDB client writes to, or that a superuser's init SQL changed, and only such a client can remove
  it.

- **`qod serve` of a private bucket or container shows its tables.** A `memory` database's init SQL
  now runs after its storage secrets (the database's own keys, the manager's store keys or the
  instance's credential chain), on Unix and Windows nodes alike. It ran before them, so the views
  `qod serve` creates over a remote prefix listed it unsigned, a private store refused, and the
  database came up with no table while provisioning reported success. A DuckLake or duckdb-file
  database's init SQL still runs before its storage secrets and catalog ATTACH. Existing databases
  are fixed at their nodes' next start.

- **qod-node refuses a remote path that holds a `.` or `..` segment.** A node now refuses, for every
  principal, any read, write, listing or glob of an `az://`, `azure://`, `abfs://`, `abfss://`,
  `s3://`, `s3a://`, `s3n://`, `r2://`, `gs://`, `gcs://`, `http://` or `https://` URL whose path
  holds such a segment (`/` and `\` both separate segments; `%2e` reads as `.`), whether a statement
  names it or a catalog lists it: `QoD: a remote path may not hold a '.' or '..' segment`. Write
  such paths without those segments.

### Contributors

Thanks to the external contributors whose work ships in this release:

- [@sinacek](https://github.com/sinacek) (#366)

## 0.15.3

### Upgrading

- **Restart every node after upgrading.** The node-side fixes below apply only to a node started
  by this release: a node started before it still runs a mask while the session has changed a
  setting, filters nothing for a row policy scoped to a table macro, and allows a rename, drop or
  retype of a table or column a policy names.

### Added

- **`QOD_AUDIT_SINK=file` hands audit and statement events to a log shipper** (#263). The manager
  appends each event, as the redacted JSON line `stdout` writes, to `QOD_AUDIT_FILE_PATH`, rotates
  it by size and by rename (`QOD_AUDIT_FILE_MAX_BYTES`, `QOD_AUDIT_FILE_MAX_FILES`) and forces it
  to disk every `QOD_AUDIT_FILE_FSYNC_INTERVAL_SEC`, so Vector, Fluent Bit or the OpenTelemetry
  Collector can tail it with checkpoints. The file is `0600` (`0640` with
  `QOD_AUDIT_FILE_GROUP_READABLE`) and holds no credential. Writes never run on a statement's
  thread: lines a slow, full or read-only disk cannot take are dropped and counted in
  `qod_journal_dropped_total{table="file"}`, and a rotated file deleted at the cap is logged at
  ERROR and counted in `qod_audit_file_deleted_total`. `examples/audit-shipper/` holds a reference
  Vector setup for Amazon S3 and S3-compatible stores, Google Cloud Storage and Azure Blob Storage.

- **Module source providers can depend on the tenant, and modules can load state before the first
  render.** `FederatedSourceProvider` gains `errors(source, tenant, reserved)` and
  `renderTemplate(source, tenant, reserved)`, `tenant` being the source's tenant id; each defaults
  to the existing method, and core now always calls these. `ManagerModule.prepare(controlPlane,
  config)`, a no-op by default, runs for every module after the module changelogs and before the
  pools are restored (which renders federated sources), so a provider can read stored state, such
  as per-tenant settings, before its first render. A failing `prepare` stops the boot, naming the
  module. A module source on a tenant-db with no tenant now fails its render.

### Changed

- **A module-provided source's form ends with its editor's Cancel and Save.** The federation form
  left its own Cancel, and a disabled, always checked "Read-only catalog" box, under a module's
  source editor, so the editor's Save (the only Save of such a source, which also saves its alias
  and description) sat mid-form and read as a save for the editor's fields alone. While an editor is
  mounted the form now shows no actions of its own, and states above the editor that the source is
  always saved read-only. An editor that fails to load shows a Cancel with its error. Built-in types,
  a module type without an editor and the loading state keep the form's Cancel.

### Fixed

- **A manifest import can no longer store a row policy that filters nothing.** The interactive
  create refused a row policy whose catalog, schema or table is blank, but the full manifest import
  and the RBAC-only import checked only the predicate and stored the scope as written. A
  whitespace-only name passed the transport's check, matched no scan, and left the table it was
  meant to filter unfiltered for the role's users. Both imports now validate a row policy with the
  create's own rule (scope not blank after trim, predicate valid) before anything is written, so a
  refused import leaves every stored policy in place, and store the canonical predicate, as the
  create does. The manager no longer sends a row or column policy whose catalog, schema or table
  (or a column policy's column) is blank after trim to a node: a principal holding one has every
  statement refused, as for an empty name, never an unfiltered read. Boot prints one stderr `WARN:`
  line per stored row or column policy whose catalog, schema or table is blank after trim
  (`BlankPolicyScopeReport`), naming tenant, role and policy id: delete each and create it again.

- **A session setting now makes masked columns unreadable for that session.** A column mask binds
  and runs under the session's settings, and a tenant user may SET some that change its result:
  `TimeZone` and `calendar` move the text of a timestamp a mask renders, so sweeping `TimeZone`
  could reveal a hidden hour. The node now refuses a mask, as it already refused a row predicate,
  while the session has set any setting of DuckDB or of an extension other than `schema` and
  `search_path`, or while a default collation is in effect (before, only `default_collation`,
  `integer_division`, `ieee_floating_point_ops` and `lambda_syntax`). A read of a masked column
  answers `QoD: column mask cannot be applied safely with its original column type` until the
  session RESETs the setting; columns without a mask read as before, and `SET schema` / `SET
  search_path` keep working. A statement prepared before such a SET is bound again when it is
  executed in a session holding row or column policies, so it is refused the same way instead of
  running its mask or predicate under the new setting.
- **A row policy scoped to a user table macro refuses the read.** Row policies apply to table
  scans only, so one naming a table macro a secure view expands filtered nothing, while a column
  policy so scoped already refused. The node now answers `a row policy scoped to a table macro;
  scope it to its base tables instead`, as for a view.
- **A signed policy naming a blank catalog, schema or table is refused by the node.** A row or
  column policy whose catalog, schema or table is empty or only ASCII whitespace now refuses the
  whole handle or policy snapshot, as an empty one did, so the statement fails closed.
- **A row-policy holder reads no row-count estimate from the catalog listings.** `duckdb_tables()`
  answered `estimated_size`, DuckDB's whole-table row estimate, to a principal holding a row policy,
  counting the rows the policy hides; MCP already withheld counts from such a principal, and the
  node refuses EXPLAIN on a row-policy table for the same reason. The metadata filter now answers
  the column NULL (every other column in place) to any principal holding a row policy, whatever
  table the policy names, including one holding `*.*.* ALL` or an explicit information_schema
  grant, whose listings it otherwise leaves unfiltered; for such a principal it rewrites
  `duckdb_tables()` only. A `duckdb_tables` spelling it cannot rewrite (no parentheses, qualified,
  with arguments, in a string, in a write, in an ORDER BY subquery) is refused to such a principal,
  and so is, as for a principal whose listings the filter narrows, a COPY of a listing and a COPY
  the gateway cannot read alone (in a batch, behind EXPLAIN or PREPARE). No other listing a non-superuser may call carries a row count or
  a size. The quack client's ATTACH sync reads no estimate and still completes.
- **A Flight SQL prepared statement answers only its own session.** GetSchema and GetFlightInfo of
  a prepared handle returned its schema to any caller holding the handle, and ClosePreparedStatement
  removed it, while Execute checked that the caller created it. All of them now answer another
  session's handle as an unknown one (`INVALID_ARGUMENT` "no such prepared statement", and a close
  that does nothing); Execute and Update no longer answer `UNAUTHORIZED` "does not belong to this
  session", which told the caller that the handle exists. GetSchema and GetFlightInfo also check the
  session as Execute does (a session gone is `UNAUTHENTICATED`, grants resolved again once the
  tenant's policy version moved), and probe a probed statement again when the session's grants
  changed since it was probed, so a revoked grant refuses the schema as it refuses the Execute.
- **The refusal of a write to a row-policy table no longer says a plain INSERT is allowed.** The
  node refuses every write to a table a principal's row policy covers, INSERT included; the
  gateway's refusal of the other writes said "only a plain INSERT of new rows is allowed". It now
  reads "refused, INSERT included". `docs/node-row-security.md`, the README and CLAUDE.md no longer
  describe column masks as a gateway rewrite: masks and row filters are both bound on the node.
- **A row or column policy respelled in another case replaces the one it names.** The node matches
  a policy's catalog, schema, table and column names as DuckDB binds names, folding ASCII letters
  only, and applies every policy of a role that matches, row policies combined with OR. Writes
  compared names exactly, so `CREATE OR REPLACE ROW POLICY ON sales.orders ...` after `CREATE ROW
  POLICY ON Sales.Orders ... USING (true)` added a second policy and the role still saw every row
  (a column policy so respelled kept an old deny or made two masks conflict). The SQL admin
  dialect now finds the policy to replace or drop by folded names: a replace rewrites that one
  policy, its names taking the new spelling, and drops any other that folds alike; a drop removes
  them all. REST `role/row-policy/create` and `role/column-policy/create` (and MCP
  `create_row_policy`, `create_column_policy`) answer `409 policy_exists`, naming the stored
  policy's id, when the role already holds one whose names fold alike, checked and inserted in one
  transaction under the role's lock. A manifest import refuses a role carrying two such row
  policies or two such column policies. Names differing in a non-ASCII letter's case (`"Clés"`,
  `"clÉs"`) stay two policies, as they are two tables to DuckDB. Boot prints one stderr `WARN:`
  line per role already holding such policies, naming tenant, role and policy ids: all of them
  apply until all but one are dropped (by id, or with one `CREATE OR REPLACE`). The dialect's
  table grants follow the same rule: `REVOKE ... ON <table>` spelled in another case than the
  `GRANT` removes every grant of that verb whose names fold alike (it answered `revoked 0` and
  left the grant in place), and a `GRANT` so spelled answers `grant already present` instead of
  adding a second row.

- **A table's snapshot list holds all of its commits** (#313). `GET
  /api/catalog/tenant/<t>/database/<db>/snapshots?table=<schema>.<table>` left out every snapshot
  of an inlined write (`inlined_insert`, `inlined_delete`, which DuckDB 2.0 uses for small writes)
  and of maintenance (`inline_flush`, `merge_adjacent`, `rewrite_delete`), and every commit from
  before the table's last rename; those snapshots showed no table in the console's snapshot panel
  and in an admin's MCP `list_snapshots` (a plain member's already named them). Every snapshot now
  names the tables it touched, and `?table=` follows a live table by its id, as `table_history`
  does, so its list spans renames and starts at a `CREATE OR REPLACE`; a table no longer live is
  still matched by name.
- **A tenant admin can no longer change another tenant's RBAC rows while a replica's cache lags.**
  The tenant that owns a role, a group, a role permission, a column policy or a row policy was read
  from the replica's in-memory RBAC cache, and the scope check admits an id it cannot place (so the
  handler can answer 404). A row the control plane held but the cache did not yet (during a
  restore, or before a peer's notification arrived) therefore let a tenant-A admin update or delete
  a tenant-B policy, permission, role or group. Ownership is now read from the control plane, and
  so are the existence and tenant checks of the role, group, membership and pool-grant writes; a
  missing id still answers 404.
- **A statement is authorized against one generation of the RBAC graph.** A cache reload cleared
  and refilled the cached graph while handshakes read it, so a principal could be resolved with a
  direct role's table grant but without a group-derived role, and so without that role's row
  filter, column deny or mask. The graph is now one immutable value replaced in a single write, and
  each effective-set resolution reads one value throughout.
- **A handshake whose user is deleted while it is resolved is refused.** A tenant user's row that
  disappeared between identification and the effective-set lookup was given an empty set, so an
  OPA tenant's OPA decided without the user's memberships. The handshake is now refused as for an
  unknown user.
- **A personal access token restricted to some roles fills row policies with its owner's roles.**
  `${roles}` in a row predicate was filled from the token's narrowed role list, so a predicate such
  as `'embargoed' NOT IN (${roles})` hid every row from the owner and showed every row to a token
  restricted to `{reader}`, on REST and MCP `run_sql`, the data edge and any other path a token
  reaches. A token still narrows the grants it carries, never the identity a policy sees: every
  identity token (`${roles}`, `${groups}`, `${user}`, `${tenant}`, `${tenantId}`) is now filled from
  the owner's own identity, also after a session resolves its grants again on a policy-version
  move. A narrowed set's session context digest and policy snapshot key include the owner's role
  and group lists, so two tokens whose owners differ never share a cached verdict or snapshot.
- **A rename, drop or retype can no longer detach or subvert a column or row policy.** Policies
  match tables and columns by name, and a principal holding none of them could change what they
  name: a migrator role or a tenant admin with DDL rights (DDL alone, no read, was enough) ran
  `ALTER TABLE t RENAME COLUMN ssn TO ssn2` or `ALTER TABLE t RENAME TO t2`, and the policy holders
  then read the new name with no mask, deny or row filter wherever a grant covered it (`*.*.*`
  included); or dropped a row predicate's column and added one of that name with a default of
  their choosing, or rewrote it with `ALTER COLUMN region TYPE VARCHAR USING 'EU'`, and the
  predicate then passed every row. qod-node now describes what an `ALTER` renames (a table, a
  view, a column or a nested field), drops (a column or a nested field) or retypes (with or
  without `USING`), and the decider refuses it to every principal but superusers, in QoD and OPA
  modes alike:
  - a rename of a table or view that a policy of the tenant names exactly (a policy whose table is
    `*` still covers the new name): `QoD: table <t> is named by a policy; a superuser must rename
    it`;
  - a rename, drop or retype of a column a column policy covering the table names (wildcard scopes
    included): `QoD: column <t>.<c> is named by a policy; a superuser must drop it`;
  - a rename, drop or retype of any column of a table a row policy covers, since its predicate
    binds the table's columns by name: `QoD: column <t>.<c> of a table a row policy covers cannot be
    retyped; a superuser must do it`.

  Every other `ALTER TABLE` stays allowed: `ADD COLUMN` and `ADD FIELD` cannot reuse a live name,
  and defaults, `NOT NULL`, constraints, comments, partitioning, sort order and table options
  change no stored value. A superuser's change is allowed as before, and leaves the policies naming
  the old names and types: re-scope them yourself, or the mask, deny or row filter stops applying
  (a mask whose type no longer matches its column refuses every read of it). Restart every node
  after upgrading: a node started before it describes none of these changes, so it keeps allowing
  them.

### Contributors

Thanks to the external contributors whose work ships in this release:

- [@Shindora](https://github.com/Shindora) (#263)

## 0.15.2

### Upgrading

- **Fleet pools created with cohorts now honour them: label your servers before upgrading.** Until
  now a fleet pool ignored its cohorts' `nodeSelector`. After this release a cohort's new nodes
  only go on servers whose labels contain the selector, so a node that restarts or is refilled
  while no free server carries the labels goes pending with reason `none_match`. Running nodes are
  not moved. Start each server with `qod fleet join --label key=value` (or `QOD_FLEET_LABELS`)
  before upgrading the manager. Pools without cohorts, and maintenance and merge nodes, prefer
  servers with no labels the selector did not ask for, and only use a labeled one when no plainer
  server is free: a preference, not a reservation.
- **A cohort node refilled before this release may restart in another cohort.** Such a node got an
  id numbered by role alone, past the pool's layout. Its cohort now comes from its id (index modulo
  the layout size), which can differ from the cohort it was refilled for, so when it restarts it
  may go pending with `none_match` or take a server of that other cohort, for as long as the id
  lives. Only pools whose cohort slots were refilled before the upgrade have such ids.

### Added

- **Fleet servers carry labels, and a cohort's `nodeSelector` places nodes on them.**
  `qod fleet join --label key=value` (repeatable) or `QOD_FLEET_LABELS=key=value,key2=value2`
  (ignored when any `--label` is given) declares a server's labels, under the Kubernetes label
  rules and at most 64. An invalid set makes `qod fleet join` exit 2 at start, and the manager
  refuses it with `400 invalid_labels`. Labels ride every heartbeat and are stored in
  `qodstate_fleet_server.labels` (no migration); a heartbeat with unchanged labels writes nothing
  and takes no row lock, and an older join that sends none leaves the stored labels alone. A claim
  for a cohort node picks only servers whose labels contain the whole selector (exact,
  case-sensitive), preferring the one with the fewest other labels, then the oldest. When no free
  server carries the labels the pool is pending with the new reason `none_match` (`needs labels
  ...; no free server has them ...`); per pool the precedence is `none_match`, `none_fits`, then
  `none_free`. Tolerations mean nothing on a fleet and are ignored, with one WARN per pool.
  Labels are read when `qod fleet join` starts: changing them means restarting it, which restarts
  the node the server runs, and the node may come back on another server. Drain the server first
  (`qod fleet drain <name>`), restart the join with the new labels, then
  `qod fleet undrain <name>`; the new labels apply to later claims. `qod fleet servers` and
  `GET /api/fleet/servers` show `labels`, the UI Servers page has a Labels column, and the UI's
  placement wording now covers Kubernetes and fleet. Labels are declared by whoever holds the join
  token: they steer placement and are not an isolation boundary.

- **A tenant admin may edit a module source that holds its secrets, when the module type opts in.**
  A `FederatedSourceProvider` that overrides `editsHeldSources = true` and `connectionOf(raw)`
  (what the source's secrets are bound to) lets anyone who may write one of its sources change its
  config while the connection stays: the secrets are kept. A write naming another connection is
  refused `409 connection_change_requires_disabled` unless it saves the source disabled; that write
  deletes every secret of the source in the same transaction and is audited
  `federation.source.upsert` `ok` with detail `cleared` (`secrets: <n>`, a count, never a name or
  a value). A source holding an `externalRef` secret, a config the provider cannot name and every
  built-in type keep the superuser-only rule, and a read-only source still stays read-only for a
  non-superuser. `GET /api/federated-source-types` gains `editsHeldSources`. The console opens such
  a source's editor editable for a tenant admin, hands the editor `ctx.heldSecrets` (the stored
  secrets' names), and takes `ctx.save(pluginConfig, secrets, {connectionChanged: true})`, which
  saves the source disabled, writes the secrets typed again, then enables it. Accepted risk:
  whoever edits such a source may reach anything the stored secret reaches on the same connection.
- **`ManagerContext.ownSources` (required) lets a module read its own stored sources.**
  `OwnSources.source(tenantDbId, alias)` answers a stored source of one of the module's own types,
  and `secretValue(tenantDbId, alias, name)` the value of its secret when held as a value (None for
  an `externalRef`). A module route uses it to call the stored endpoint with the stored secret,
  after authorizing its caller, and never logs the value. A module's own tests that construct a
  `ManagerContext` pass an `OwnSources` stub (an always-empty one, or their own).

### Changed

- **A connection change of a module source whose type opts into held-source edits must be saved
  disabled, superusers included.** For such a type, an enabled write over a source holding value
  secrets whose config names another connection is now `409
  connection_change_requires_disabled` for every caller: save it disabled (its secrets are
  deleted), set its secrets, then enable it. Built-in types and module types that do not opt in
  are unchanged.

### Fixed

- **A refilled cohort slot keeps its cohort on every backend.** A slot's cohort is its position in
  the creation layout (index modulo the layout size). On Kubernetes a refilled cohort slot lost its
  placement (node selector and tolerations) and could start on any node.

## 0.15.1

### Added

- **`QOD_DATA_DIR` moves the CLI's durable state directory.** `qod serve`, `qod start`, `qod stop`,
  `qod status` and `qod admin` keep the embedded Postgres, DuckLake data and certificates under the
  platform user data dir; set `QOD_DATA_DIR` to put them elsewhere. Together with `QOD_CONFIG_FILE`
  it gives a second, fully separate install on the same machine, such as a throwaway one for a
  sample project, without touching the first one's password, data or CLI profile.

- **Module source types in the console.** The federation form's type picker lists module-provided
  source types after the built-in four, and mounts a type's console editor
  (`FederatedSourceProvider.editor`, source editor contract 1) in place of the type's fields; core
  still saves the source and its secrets, never leaving an enabled source without them.
  `GET /api/federated-source-types` lists the module types. See docs/connector-spis.md.

### Upgrading

- **Check the boot output for column masks that do not return their column's type.** qod-node
  applies a mask only when its result has exactly its column's type, and refuses every read of
  the column otherwise (`QoD: column mask cannot be applied safely with its original column
  type`). At each boot the manager now prints one `WARN:` line on stderr per such mask and DuckLake
  database, naming the tenant, the role, the policy id, the column, the mask's type and the
  column's, never the mask. Rewrite each with the `TRY_CAST` form below, or use `NULL` or a deny.

### Fixed

- **A column mask can be written for a column that is neither text nor DOUBLE.** The allowed mask
  forms produced only text or DOUBLE results, and refused every cast to another type, while
  qod-node refuses a mask whose result does not have its column's type: on an `INTEGER`, `DATE` or
  `DECIMAL` column, for instance, every mask but `NULL`, a constant of that type or a deny made the
  column unreadable to the principals it covered. A mask may now end in `TRY_CAST(<x> AS <type>)`
  to an integer type, `FLOAT`, `DECIMAL(p, s)`, `BOOLEAN`, `DATE`, `TIME`, `TIMESTAMP` (and its
  variants), `INTERVAL`, `UUID` or `BLOB`, `<x>` being a DOUBLE result, a text form, `length` /
  `hash` or a constant: `TRY_CAST(round(TRY_CAST(salary AS DOUBLE) / 1000) * 1000 AS INTEGER)`,
  `TRY_CAST(left(CAST(born AS VARCHAR), 4) || '-01-01' AS DATE)`. A `TRY_CAST` of the bare column
  or of a form of unknown type to such a type stays refused, as one over a `BIGNUM` value raised
  an internal error that invalidates the database. A create or an update of a mask whose result
  does not have its column's type is now refused (`400`, naming the column, both types and the
  `TRY_CAST` form) where the tenant's DuckLake catalogs show the column; a manifest import is not
  checked, so a backup always restores, and the boot report lists what it stores.
- **A replica that cannot serve a session's policy snapshot no longer takes healthy nodes out of
  routing.** A node refuses the session handle's prelude with `QoD: policy snapshot unavailable;
  retry` when it cannot fetch the principal's column and row policies from the replica that minted
  the handle (the snapshot evicted from the replica's cache, or the replica slow or unreachable).
  The statement is retried on another node, as before, but each node it reached was marked
  unhealthy (`handle_refused` in the pool's `statusDetail`) until the next health probe, so one
  outage on the replica's side could leave a pool with no routable node. The node's health is now
  left as it is, and the refusal's retry marker, `(qod-retry ...)`, is left out of the text a client,
  the log and the history read. Every other refused session handle still marks its node.
- **The boot report of stored masks outside the allowed forms says what happens to them.** It said
  such a mask keeps applying as stored and that an error evaluating it may quote the unmasked
  value. qod-node applies such a mask as a deny (every read of its column under the role is
  refused) and turns an evaluation error into NULL; the line now says so.
- **The boot report of stale row policies quotes the refusal readers get.** It said every read of
  the table under the role is denied with `row policy failed to apply`, the gateway's text before
  row policies moved to qod-node; readers get `QoD: row policy could not be bound to its table`,
  which the line now quotes.

## 0.15.0

### Upgrading

- **Column policies now run exclusively in the native node.** Deploy and restart
  protocol-10 nodes (signed handle version 8) with every manager replica. Gateway
  CLS rewriting, its JSQL column resolver, schema probes, mode/unresolved-table
  settings and rewrite/catalog metrics are removed. `QOD_CLS_ENABLED=false` remains
  the kill switch. Native CLS applies type-preserving masks and denies to bound
  source scans; unsupported types, generated-output/view-scoped policies and writes
  to covered tables refuse. Gateway guards also refuse writes or batches reading a
  CLS-covered table, even when they project only unprotected columns. Invalid new
  masks are refused on every write/import path; unusable stored masks become scoped
  denies. Both policy kinds share a signed, paged snapshot cached by context and version;
  handles stay small as policy counts grow. Wildcards target base tables, and native
  refusals count once. Evaluation errors become NULL. Historical-name and metadata
  guards remain. See [the design and limits](docs/node-column-security.md).

- **Enabled row policies now run only on qod-node's bound DuckDB plan.** The gateway
  row-policy SQL rewrite and `QOD_RLS_ENFORCEMENT` selector are removed. `QOD_RLS_ENABLED`
  remains the kill switch. Deploy and restart protocol-10 nodes; signed handles are version 8.
  Base-table policies apply through views and resolved scans. Writes to covered target tables
  (INSERT included), view-scoped policies and unsupported predicates refuse. Table ACLs still
  govern access; no applicable policy leaves reads unfiltered. Policy snapshots are signed and
  paged; invalid stored predicates deny only their scopes. Fresh object creation is allowed,
  caller setting overrides and EXPLAIN of protected scans refuse. See
  [the design and rollout guide](docs/node-row-security.md).

- **Restart every node after upgrading** so it runs DuckDB 2.0.1 (see Changed): a node an
  earlier release started keeps running DuckDB 2.0.0 until it restarts. On Kubernetes that means
  the new node image; fleet servers need this release's `qod fleet join`, which bundles the 2.0.1
  qod-node. No catalog migrates, so this upgrade rolls back without a restore.
- **Check the boot output for row policies that name a column their table no longer has.** From
  this release such a policy denies every statement reading its table under its role (see the
  second Security entry), where it used to apply unchecked. At each boot the manager prints one
  `WARN:` line on stderr per such policy and DuckLake database, naming the tenant, the role, the
  policy id, the table and the missing columns, and one per policy whose predicate cannot be
  applied at all; update or delete each. It checks policies that name their schema and table, a
  wildcard catalog against each of the tenant's DuckLake databases holding the table; a wildcard
  schema or table is not checked.
- **Check the boot output for column masks outside the allowed forms.** A new mask may use only
  the forms listed in the last Security entry; one stored before keeps applying as stored. At each
  boot the manager prints one `WARN:` line on stderr per stored mask that a create would now
  refuse, naming the tenant, the role, the policy id, the table, the column and the kind of each
  refused part, never the mask. Rewrite each with the allowed forms: `md5`, `sha1`, `sha256` and
  `length` over `CAST(<column> AS VARCHAR)` (`md5(email)` is refused, `md5(CAST(email AS
  VARCHAR))` is not), numbers over `TRY_CAST(<column> AS DOUBLE)`, subscripts with constant
  indexes only.
- **Check stored row predicates and masks that the parser read only in part.** A predicate is
  stored as written; one that holds DuckDB's `//`, `=>`, `:=`, `#` or another token the parser
  stopped at is now refused at create and update, and one stored before is refused at rewrite
  time, denying the statements reading its table, and the boot report of stale row policies lists
  it as a predicate that cannot be applied, for the policies that report checks; update each. A
  mask was stored as the part the parser read (a mask using `//` was stored as the part before it,
  which can be the bare column): check the stored text of each mask, which no check can tell from
  one written so.

### Security

- **Optional row filtering on DuckDB's bound plan.** The manager signs identity-filled
  row policies into each session handle. qod-node binds each predicate against its own
  table, adds a protected filter at every matching scan, and verifies placement again
  before optimization. DuckDB's secure-view optimizer boundary protects caller expressions
  from hidden rows. Policy evaluation failures become NULL and hide that row; binding
  failures return a fixed refusal. Prepared statements rebind when signed policies change.

- **A row policy no longer filters a reference that DuckDB binds to a CTE.** A statement whose
  WITH clause declares a CTE named like a table the caller holds a row policy on had its
  references to the CTE filtered as if they read that table. Inside the filter the name still
  meant the CTE, so the policy's predicate was evaluated against another table of the statement
  instead, which told the caller, row by row, whether that other table's values satisfied the
  predicate. An unqualified reference is now left as written when a CTE of its name is in scope
  where it stands, as DuckDB 2.0 scopes CTEs (WITH RECURSIVE bodies included), and both the CTE's
  name and the reference are unquoted or quoted with nothing but double quotes or backticks
  around a plain name; so is `recurring.<name>` anywhere in the recursive term of the recursive
  CTE `<name>`, which DuckDB binds to that CTE. Every other reference to a row-policy table is
  filtered as before: a qualified name (`recurring.<name>` outside that term included), one no
  CTE of its name covers, and one whose spelling or whose CTE's spelling holds a bracket or a
  quote inside the name. A statement reading a row-policy table where the gateway cannot place a
  reference or a WITH clause in its scope is refused.
- **A row predicate reads only its own table.** The filter wrapped around a row-policy table
  named its columns bare, and DuckDB binds a name the table does not have to another FROM item
  of the statement. A predicate naming a column the table no longer has (a column dropped or
  renamed after the policy was written) therefore read a column of an item the caller placed
  beside the table, and could admit every row. Two changes close it:
  - Such a policy now fails to apply, and the statement is denied with `row policy failed to
    apply (ref <12 hex digits>) - contact an administrator`, which names neither the policy, the
    predicate nor the column. The manager logs the reference at ERROR with the tenant, pool,
    user, table, roles, policy ids, cause and missing columns, and the denial's `data-denial`
    audit event carries the same under `rowPolicyRef`, `rowPolicyTable`, `rowPolicies`,
    `rowPolicyRoles`, `rowPolicyCause` and `rowPolicyMissingColumns`, so a tenant admin finds
    the policy a user's reference names. Every other failure to apply a row policy reads the same
    way. The
    gateway reads the table's columns from the catalog the column policies use. A time-travel
    read `AT (VERSION => n)` is judged on the columns of snapshot `n`, any other clause on the
    current columns. A table whose columns cannot be read is handled as
    `quack-on-demand.cls.unresolvedTable` (`QOD_CLS_UNRESOLVED_TABLE`) says for column policies:
    `pass` (the default) applies the predicate unchecked, `deny` refuses the statement.
  - The filter reads its table under an alias drawn at random for each filtered table
    (`__qod_rls_` and 32 hex digits), and each column of the predicate is qualified with it, so
    a column the table lacks is a binder error on the node even where the gateway could not
    check it. The alias is unpredictable and never shared, because DuckDB also looks an unbound
    qualified name up as a struct column of the caller's other FROM items, and a caller can bring
    in a column of any name without writing it (a view, a file's JSON keys, a PIVOT over data
    values).

  A column the predicate qualifies by its table's own name keeps working; another qualifier reads
  as a struct field of the table; `rowid`, lambda parameters and `current_user`, `user`,
  `current_role`, `session_user`, `current_schema`, `current_catalog`, `localtime` and
  `localtimestamp` are left as written. A predicate holding a subquery whose columns are not all
  qualified by the subquery's own FROM items or by the table's name fails to apply.
- **Functions that return the statement's text are refused to principals with column or row
  policies, and error messages answered to them no longer carry DuckDB's excerpt of the rewritten
  statement.** The gateway applies such a principal's masks and row filters by rewriting the
  statement, and the node runs the rewrite, so these functions and the excerpt in an error showed
  the policies' expressions (a mask's salt, a row filter's predicate and its alias). Two changes:
  - The functions that return the running statement's text, `current_query()`, its
    `pg_catalog.current_query()` macro, `duckdb_prepared_statements()` and the
    `pg_catalog.pg_prepared_statements` view, are refused to any principal holding at least one
    column or row policy, whatever table the policy names, on every statement kind. The gateway
    refuses a statement whose own text names one of them; the node's decision refuses them wherever
    the plan reaches them: a direct call, a view or a secure view (one another user created
    included), a generated column, a default, a CHECK constraint, a `query()` literal, a
    `SET VARIABLE` value, a `LIMIT` or `OFFSET`. The node's refusal reads `QoD: function <name> is
    not available to principals with column or row policies` (`view <name>` for the view), is
    permanent and is booked as a denial. Some arguments DuckDB evaluates while binding, in a view
    body or other stored SQL, are not covered yet.
  - Error messages answered to such a principal no longer carry DuckDB's excerpt of the rewritten
    statement: the excerpt around the error position (the `LINE <n>:` line and the caret line under
    it) is left out of every node error on FlightSQL, the native Quack front door, MCP `run_sql` and
    the REST APIs, and out of the statement history and audit, and so are an error's `position`
    and `location`, offsets into the rewrite, both in a JSON message (`errors_as_json`) and in the
    extra info the native Quack front door relays, and what a refusal of the rewrite would quote of
    it. The manager logs such a refusal in full at ERROR, on one line, and the native Quack front
    door answers a node error it cannot read with a fixed text, the error itself in the manager's
    log.
  - Principals without policies keep `current_query()`, `duckdb_prepared_statements()` and the
    excerpt; superusers keep all four functions and the excerpt. Prepared statements themselves are
    unaffected: FlightSQL prepared statements keep working for policy holders, masks and row
    filters applying as before.
- **Column policies hold for a column named like a SQL keyword.** A mask or deny on a column
  named `current_date`, `current_time`, `current_timestamp`, `current` or `current_timezone` (a
  CSV or Parquet header can create one) did not apply: the policy rewriter read the bare name as
  the keyword, while DuckDB reads the column, so its raw value reached the client. The same held
  for a column named `key`, `prior`, `nextval`, `connect_by_root`, `exists`, `minus`,
  `distinctrow`, `high_priority`, `straight_join` or one of the `sql_*` select modifiers when
  another word follows it (`key k`), and for one named `year`, `month`, `day`, `hour`, `minute` or
  `second` read as a function's argument (`max(year)`), and for one named `output`, `preferring` or
  `xor` before `ORDER BY` in an aggregate's arguments (`list(output ORDER BY id)`), which the
  rewriter read as no argument at all. Each is now read as DuckDB reads it, so its mask or deny
  applies in every clause, and the protected-write guard and the row policy rewriter read the
  statement the same way, so an `INSERT ... SELECT` or `CREATE TABLE ... AS SELECT` can no longer
  copy such a column out. Under column or row policies, a statement whose parse keeps fewer
  arguments of a call than its text gives is refused. A SQL value name (`current_date`,
  `current_user`, `user`, `localtime` and the others) binds the column when the select's own FROM
  has it and the function
  otherwise, except inside an aggregate's arguments (a method call such as `user.max()` included),
  where DuckDB can bind an enclosing query's column: there it is refused when an enclosing table
  has a protected column of that name. Read
  bare in a subquery outside an aggregate, a column named `current_user`, `session_user`, `user`,
  `current_role`, `current_schema`, `current_catalog`, `localtime` or `localtimestamp` is now the
  function, as DuckDB reads it, instead of a refusal. Under column policies, a statement using
  `@` (DuckDB's absolute value operator, which the rewriter read as no column) or a column named
  `interval` followed by another word is refused; write `abs(<column>)` or quote the name.
- **Method-call syntax is read as DuckDB reads it under column policies.** DuckDB reads
  `<expression>.f(args)` as `f(<expression>, args)`, chains included (`user.upper().max()`), and
  the policy rewriter held such a call as a dotted name with no column in it. A chained method-call
  aggregate in a subquery read the enclosing query's column, and `ssn.max() FILTER (WHERE true)`
  read any masked or denied column raw, in the select list, as a `HAVING` test or inside an
  `INSERT`. With a receiver named `pg_catalog`, `information_schema`, `temp`, `memory` or the
  catalog's alias, it read a whole row. For a column policy holder, a method call on anything but a
  name (a call, a subscript, a parenthesized expression, a list, struct or string literal) is now
  written as the plain call DuckDB makes of it before any policy step reads the statement. A
  method call on a name is judged against the names in scope: its column's mask or deny applies
  when the name is a column, and an aggregate, window or ordered-set call in that form is refused
  whenever its qualifier may name a column, a table or an alias of the statement. A call's
  dotted name is judged whole: only `<fn>`, `main.<fn>` and `system.main.<fn>` are DuckDB's own
  functions, and a name with a part left over after `main` or `system.main` (`main.t.max()`, the
  table `main.t`) is a method call, refused with `FILTER`, `OVER` or `WITHIN GROUP` after it. A
  call qualified by another schema or catalog that nothing in scope is named after (a function of
  the tenant's own) is left
  as written. Also refused: a method call followed by `FILTER`, `OVER` or `WITHIN GROUP` on
  anything but a name, and one with `DISTINCT` or `ALL` in its arguments or on a typed literal, a
  cast, a `CASE` or a name of more than two parts. Write those as function calls. A statement whose
  parse keeps fewer arguments of a call than its text gives is refused, call by call. The words of
  the entry above are no longer quoted in `PRIMARY KEY`, `FOREIGN KEY` and `IF [NOT] EXISTS`, nor
  after `$` or `::`.
  - A stored mask or row predicate written in method form (`ssn.left(2) || '***'`,
    `region.upper() = 'EU'`) is read the same way, when it is created and when it is applied. A
    method-form mask reading another column is refused at creation. If it was stored before, it is
    refused when its column is read.
- **A mask now reads the same column as the reference it replaces.** A mask names its column
  bare, and was spliced as stored, so in a subquery or beside another table holding a column of
  the same name it could read that other column, part of a denied one included, or fail as
  ambiguous. Each column the mask names is now written as the reference it replaces, qualifier and
  quoting included, so the mask reads exactly the column the statement named; a lambda's
  parameters are left as written. A mask that calls `current_date`, `current_time` or
  `current_timestamp` keeps calling the function beside a column of that name.
  - Creating or updating a mask that reads another column than its own is now refused wherever the
    column appears (inside `IN`, `IS NULL`, `BETWEEN`, `NOT`, a list, or through `@`), and so is one
    holding a star, a `COLUMNS(..)` expression or a statement parameter; the check used to follow
    functions, operators, `CASE` and `CAST` only. A mask stored before, or imported
    from a manifest (which does not check masks), that reads another column is refused when a
    statement reads its column: that refusal is what guards such a row. Review stored masks before
    upgrading.
- **A result column's name no longer carries a mask or a row predicate, and a mask uses only forms
  that cannot raise an error quoting a value.** Three ways in which a principal holding a column
  mask or a row policy could learn more than the policy shows:
  - DuckDB names an unaliased select item after its expression. An item that held a masked column
    inside a call, an operator or any other expression was named after the rewritten expression,
    so the name of the result column spelled out the administrator's mask, constants and salts
    included, on every door (the FlightSQL schema and stream, the native front door, MCP, the REST
    data edge). The row policy rewriter replaces each table with a filtered view holding the
    administrator's predicate, so an item holding a subquery over such a table (a scalar subquery,
    `EXISTS`, `IN (SELECT ..)`, `ARRAY(SELECT ..)`) was named after the predicate, for a holder of
    a row policy alone too. Every select item either rewriter changes and the caller gave no alias
    now gets one: a bare column keeps its own name, as before, and any other item is named after
    its text as the gateway's parser prints it before either rewrite, trimmed, a line break read
    as a space, once (an item the column rewriter named keeps that name). This holds at any depth
    a name can reach the client from (a derived table or CTE an outer query reads, a struct of
    one, a set operation's first arm, a scalar subquery, the FlightSQL prepare probe); a column
    list the caller writes on a CTE or derived table still wins, and an item the rewriters did
    not change keeps DuckDB's own name, except in a `UNION [ALL] BY NAME`, where
    every unaliased item that is not a bare column is named so, so that the arms still match.
    Clients holding a policy see different names for such items than before, and the name can
    differ from the one DuckDB gives the same item to a principal holding none: a call, a nested
    call, a scalar subquery and `CAST(.. AS ..)` read the same (`lower(email)`), while an
    operator, a comparison or `CASE` reads as written where DuckDB adds parentheses
    (`email || 'x'` where DuckDB says `(email || 'x')`), a function name keeps the caller's case
    (`LOWER(email)`, `coalesce(..)` where DuckDB says `lower(email)`, `COALESCE(..)`), `::` stays
    `::` where DuckDB says `CAST(..)`, a quoted or backtick-quoted column keeps double quotes
    (`lower("email")`), `LIKE` stays `LIKE` where DuckDB says `~~`, a method call reads as the
    call DuckDB makes of it (`lower(email)` where DuckDB says `email.lower()`), and the parser's
    spacing replaces the caller's (`lower( email )` reads `lower(email)`). Give such an item an
    alias to fix its name. An `ORDER BY` naming such an item's text, or a later item naming it,
    now binds to the item where it bound to a column of that name.
  - A mask DuckDB cannot evaluate on a row answers with DuckDB's error, and DuckDB's conversion,
    parsing and overflow errors quote the value they failed on: the unmasked value. A new or
    updated mask may now use only the forms DuckDB 2.0.1 answers, over a value of any type the
    column may have (its type is not known when the mask is written), with no error quoting the
    value; anything else is refused (`400`, naming each part that is not allowed and listing the
    allowed forms). The allowed forms: string and numeric constants, `NULL`, the column; `||` and
    `concat`; `CAST(.. AS VARCHAR)`, `TRY_CAST(.. AS VARCHAR)`, `::VARCHAR` (or `TEXT`,
    `STRING`); `hash`; a subscript or a slice (`email[1]`, `email[1:3]`, `tags['k']`, nested) whose
    indexes are integer or string constants and whose bounds and step are integer constants;
    `upper`, `lower`, `trim`, `ltrim`, `rtrim`, `left`, `right`, `substr`, `substring`, `lpad`,
    `rpad` and `regexp_replace` with constant arguments over any allowed form, the bare column
    included (DuckDB answers each with text or a binder error over a value of every type); over
    text only (write `CAST(<column> AS VARCHAR)` first) `md5`, `sha1`, `sha256` and `length`;
    `coalesce` and
    `CASE WHEN <x> IS [NOT] NULL THEN .. END` whose values are string constants or NULL beside
    text forms only or one other form; `nullif(<x>, <string constant or NULL>)`; and DOUBLE
    arithmetic: `TRY_CAST(<x> AS DOUBLE)`, `/` by a numeric constant other than 0, `%` by a
    positive integer constant, `round` (with an integer constant), `floor`, `ceil`, and `+`, `-`,
    `*` and a minus sign over those and numeric constants (`round(TRY_CAST(salary AS DOUBLE) /
    1000) * 1000`). Function names are written plain, never quoted or qualified. Some allowed
    forms can still fail with an error that holds no value: a regular expression, a subscript or
    an argument constant DuckDB refuses, a string constant `nullif` or `coalesce` cannot cast to
    the column's type (the error quotes the constant). The forms `TRY(...)`, a comparison, a
    boolean operator, `AT TIME ZONE`, a cast to any other type, a subscript whose index is not a
    constant (DuckDB casts the index, and the cast quotes a value it was read from), and `md5`,
    `sha1`, `sha256`, `length` or a number function over the bare column (which DuckDB casts
    implicitly, and a cast of a `VARIANT` or `BIGNUM` value quotes it) are refused.
  - A mask or a row predicate the parser read only in part was stored shorter than written or
    judged on a part of itself: the parser stops at a token it cannot read (`=>`, `:=`, a word)
    and reads `//`, DuckDB's integer division, as a comment, so a mask using it was stored as the
    part before it, which can be the bare column, and a row predicate's checks saw only its first
    part (and a closing parenthesis in it could join the next policy's predicate, admitting every
    row). Both are now refused unless the parser reads all of the text, `#` included, and a stored
    predicate or mask is read whole at rewrite time too or the statement is refused: a mask a
    manifest import stored that the parser cannot read whole now refuses every read of its column,
    where it applied as the part the parser read. A stored mask that reads whole keeps applying as
    stored, and the manager reports each that a create would now refuse at boot.

- **A row-policy holder's UPDATE, DELETE and MERGE on a table their policy covers are now
  refused.** Neither policy rewriter reads a write, so such a write reached every row of the
  table, the rows the policy hides included, and its WHERE or RETURNING read them. For a
  principal holding a row policy on the table a statement writes, the protected-write guard now
  refuses UPDATE (with or without WHERE, FROM or RETURNING), DELETE (with or without WHERE, USING
  or RETURNING), MERGE INTO it, TRUNCATE, an upsert (`ON CONFLICT DO UPDATE`, `INSERT OR
  REPLACE`) and an INSERT with RETURNING, with `<table> is protected by a row policy, and writes
  to a row-policy table are refused`. A plain INSERT of new rows (VALUES, or a SELECT over tables
  with no policy) is allowed as before, including rows the holder's predicate would not show.
- **A column-policy holder's write to a table their column policy covers can no longer read a
  masked or denied column of it.** An UPDATE, DELETE, MERGE or INSERT that read such a column of
  the table it writes, in its WHERE, ON or SET clauses, its RETURNING or its ON CONFLICT clause,
  read the column's true value. It is now refused with `<table> is protected by a column policy,
  and a write to it cannot read a masked or denied column`. This covers the column by name,
  qualified by the table, its schema or its catalog; as the receiver of a method call
  (`email.upper()`, in any clause, aggregate and window forms included); and through the table's
  whole row, a star or `COLUMNS(...)`. A write that assigns that column without reading it stays
  allowed, and so does one that reads only the table's other columns or the columns of other
  tables.
- **A policy holder's write that touches a table their row or column policies cover can no longer
  use a positional reference (`#n`).** DuckDB numbers `#n` differently by clause, and in an
  upsert over the proposed row first, which is as wide as the INSERT's source, so `#3` could name
  a protected column. Every `#n` in such a write is refused, wherever it appears, with `<table> is
  protected by a column/row policy, and a write touching it cannot use a positional reference
  (#n)`; name the columns instead.
- **A policy holder can no longer alter, drop or replace a table their own row or column
  policies cover.** A rename of the table or of a column moved it out from under its policies,
  `ALTER COLUMN ... TYPE ... USING` copied a protected value into another column, and DROP or
  `CREATE OR REPLACE` (CTAS included) removed the rows a row policy hides. Every ALTER TABLE
  form, DROP and `CREATE OR REPLACE` (of a table or a view) of such a table is now refused, with
  `<table> is protected by a column/row policy, and altering, dropping or replacing it is
  refused`. `DROP SCHEMA` (with or without CASCADE) of a schema that may hold such a table is
  refused too, with `schema <schema> holds a table protected by a column/row policy`; a policy
  whose schema is a wildcard covers every schema. A CREATE that replaces nothing is allowed.
  COMMENT ON and CREATE INDEX on such a table were already refused to policy holders, as
  statements the guard cannot analyse. Principals with no policy on the table are unaffected.
- A write's RETURNING and ON CONFLICT clauses now count as reads for the protected-write guard,
  so one that reads a protected table is refused like any other read into a write (DuckDB 2.0
  refuses a subquery there too).

### Changed

- **DuckDB 2.0.1.** Engine, nodes and JDBC move to DuckDB v2.0.1 (`org.duckdb:duckdb_jdbc:2.0.1.0`)
  and duckdb-quack to `3bc63c01`, the commit the v2.0.1 quack extension ships. The Quack protocol
  stays 3, so DuckDB 2.0.0 and 2.0.1 clients both reach the native front door. DuckLake catalogs
  stay at version 1.1 and DuckDB's storage version is unchanged: nothing migrates. Every
  libquackwire and qod-node native is rebuilt against the release. What the release changes for
  QoD users:
  - The 2.0.1 quack client extension refuses `READ_ONLY` and every ATTACH option but `token`,
    `secret`, `disable_ssl`, `ssl_fingerprint`, `client_id` and `heartbeat_timeout`, so a
    2.0.1 client's `ATTACH 'quack:host:9494' (TYPE quack, READ_ONLY, ...)` now fails on the
    client: drop `READ_ONLY` and grant the user read-only access instead.
  - The functions and settings 2.0.1's extensions add (the aws extension's S3, S3 Tables and
    CloudFormation table functions, `iceberg_partitions`, `iceberg_schemas`,
    `iceberg_expire_snapshots`, `parquet_page_index`, `duckdb_live_query_metrics`,
    `s3_use_global_endpoint`, `parquet_use_page_index` and others) are superuser-only on nodes.
  - A subquery as a COPY option value now parses; the node refuses it to non-superusers as a
    computed option (`needs one literal string`) instead of as a parse error.
  - The iceberg extension now needs avro loaded first. Nodes install avro before any Iceberg
    source's setup SQL runs, and autoloading loads it, so Iceberg sources are unaffected; an
    initSql that loads iceberg on a node without avro installed fails.
- **Unknown federated `sourceType` values.** A stored or imported federated source whose
  `sourceType` names no built-in type is now treated as a plugin source: it is refused at write
  time and skipped at render (its siblings still attach) unless a loaded module provides that
  type, instead of being read as `sql`. A misspelled `sourceType` in a manifest is therefore
  refused with `unknown sourceType '<value>' (expected one of: ...), or its module is not loaded`.
  A NULL or blank stored value still reads as `sql`.
- The Compare tab of a catalog table picks Schema or Data with two mutually exclusive checkboxes
  instead of two buttons.

### Fixed

- **`branch_changes` (and `GET .../changes`) no longer show missing or stale row conflicts as
  current** (#298). Only a proposal computes row conflicts, so before one the reply had no
  `rowConflicts` although main changed the same cell, and after an early one it kept that
  proposal's numbers once main moved (the merge itself was refused, `409 conflicts_changed`). The
  reply now carries `rowConflictsStatus`: `current` (the open proposal's, main and the branch
  where it read them), `stale` (either moved since: the numbers are left out, propose again) or
  `not_computed` (no open proposal). It also carries `countsAre: change_events`: its
  `inserted` / `deleted` / `updated` count one event per snapshot a row changed in (a row set
  back to its fork value still counts), where a proposal's counts are net. The `branch_changes`
  and `diff` tool descriptions say so.
- **The admin console shows the row-conflict status and what the counts mean** (#298). The
  change set of a branch now says, under its table, that the row conflicts are out of date (`stale`:
  propose again) or are computed when the merge is proposed (`not_computed`), where the row
  conflicts section was simply missing; and the Inserted / Deleted / Updated headers carry a
  tooltip saying they count change events, not net changes.
- **The MCP discovery tools answer a plain tenant member** (#297). `list_databases`,
  `list_tables`, `describe_table` and `table_history` read through the catalog handlers' admin
  gate, so every member who was not an admin got `tenant_forbidden: session has no admin grant on
  tenant '...'` while `run_sql` worked with the same token. A member now gets the databases of
  their tenant with a pool they may connect to (name, kind and those pools, within the token's
  axes), and the schemas and tables their grants cover for reading (`RO`, `RW` or `ALL`, what
  their `SHOW TABLES` lists). A table outside them answers `not_found` like one that does not
  exist, and storage paths (`folder`, data files) are left out of a member's replies. A member
  holding any row policy gets `-1` for every row and file count (`rowCount` and `dataFileCount`,
  and a commit's `rowsAdded`, `rowsRemoved`, `filesAdded` and `filesRemoved`): the catalog counts
  the whole table, so the numbers would tell how many rows the policy hides. Admins get what they
  got. The `iceberg` arguments still need an admin.
- **`list_snapshots` answers a plain tenant member** (the follow-up #297 left). It read with the
  admin gate, so a member got `tenant_forbidden` there too. A member now reaches the database as
  the four tools above do, and gets only the snapshots that touched a table their grants cover
  for reading, each naming only those tables, with `changes` empty (the raw text lists the whole
  database's activity). Inlined writes and maintenance (a flush, a merge) on a table they read
  count as touching it; a snapshot of a schema-only DDL, or with no table, does not. A table is
  judged by the name it has now, the one its stable id stands for (as the node judges a read at
  any snapshot): a snapshot of a dropped table is hidden from a member, and a table renamed away
  from a name they can read stays out of their sight. A member holding a column or a row policy
  also loses the snapshots of a table whose name has been another table's or whose columns were
  renamed, as for time travel. When the
  snapshot also touched a table they cannot read or has a change that names no table (a view, a
  verb a later version adds), its `commitMessage` is null and `rowsAdded`, `filesAdded` and
  `filesRemoved` are `-1`; the counts are also `-1` on every snapshot for a member holding a row
  policy, which alone leaves the message. The author is shown. Tags are kept on every snapshot
  they can see, judged one by one however old the snapshot and whatever `limit`. `limit` applies
  after the filtering, over the newest 50 times `limit` snapshots, 1000 at most, so a member may
  get fewer than `limit`. What stays visible: gaps in snapshot numbers and jumps in
  `schemaVersion` show that a write or a DDL they cannot see took place, not where. Admins get
  what they got.
- **The Quack door serves clients that send each statement as `<alias>.query('<sql>')`** (#299),
  such as Columnar's `quack` ADBC driver: they signed in, then every statement failed with
  `Catalog Error: Table Function with name query does not exist!`. The DuckDB client binds that
  macro through the attached catalog's `main` schema, which it builds from `duckdb_schemas()`, and
  the metadata filter hid `main` from a principal holding no grant in it (an admin's attach
  worked). The filtered `duckdb_schemas()` now always keeps the session catalog's `main` row; the
  tables in it stay filtered.

### Added

- Connector extension points: `ProtectedScan` makes a linked connector lower row policies before its candidate limit and seals the result; `QOD_EXTRA_EXTENSIONS` links extra static extensions into qod-node; modules can contribute federated source types (`FederatedSourceProvider`) and classify their nodes' linked functions; `qod federation create --type <wire> --plugin-config <json>` creates a source of a module-provided type. See docs/connector-spis.md.

## 0.14.2

### Upgrading

- **Before upgrading, check every stored column policy, row policy and grant whose names hold a
  non-ASCII letter.** Names now match as DuckDB binds them (below). A column policy or row policy
  spelled with another case of a non-ASCII letter than its table's or column's (`"CLÉS"` for the
  table `"Clés"`) no longer masks, denies or filters from the first boot of this release: the
  column goes out raw and every row is visible (it fails open). A grant so spelled no longer
  grants (it fails closed). Run this query against the control-plane database (`qod` by default)
  before upgrading; it lists every such row (every name holding a non-ASCII character, correctly
  spelled ones too), and respell each one that does not name its object exactly as stored, ASCII
  case aside:

  ```sql
  SELECT kind, tenant_id, role, catalog_name, schema_name, table_name, column_name FROM (
    SELECT 'grant' AS kind, r.tenant_id, r.name AS role, p.catalog_name, p.schema_name, p.table_name,
           NULL AS column_name
      FROM qodstate_role_permission p JOIN qodstate_role r ON r.id = p.role_id
    UNION ALL
    SELECT 'column policy', r.tenant_id, r.name, c.catalog_name, c.schema_name, c.table_name,
           c.column_name
      FROM qodstate_role_column_policy c JOIN qodstate_role r ON r.id = c.role_id
    UNION ALL
    SELECT 'row policy', r.tenant_id, r.name, w.catalog_name, w.schema_name, w.table_name, NULL
      FROM qodstate_role_row_policy w JOIN qodstate_role r ON r.id = w.role_id
  ) AS rows
  WHERE octet_length(concat(catalog_name, schema_name, table_name, column_name))
     <> char_length(concat(catalog_name, schema_name, table_name, column_name))
  ORDER BY tenant_id, role, kind;
  ```

  After the upgrade, boot prints the same rows as `WARN: tenant '...' role '...': the grant |
  column policy | row policy on ... names a non-ASCII letter that has another case` (stderr).
- An OPA tenant whose Rego compares table, schema, catalog or column names holding a non-ASCII
  uppercase letter: update it to the new folding (below) before upgrading. A deny rule written
  against the old lowercased form stops matching, and so allows.
- **This release is one way.** Rolling back from it needs a restore of the control-plane database
  backup taken before the upgrade: an older manager reads every staff user as a superuser, with
  full data access. The release gate records that, so an older release with the gate refuses to
  boot on the upgraded control plane.
- In an HA deployment, finish the rollout before creating staff users: a replica still on an older
  release reads each staff user as a superuser.
- Before upgrading, check that no tenant row has the kind `staff`, which Liquibase 0061 refuses
  (a kind was free text before 0.11.0): on the control-plane database,
  `SELECT tenant, username, kind FROM qodstate_user WHERE tenant IS NOT NULL AND lower(kind) = 'staff'`
  must return nothing. Change the kind of any such row first (`qod user update --kind user`, or an
  `UPDATE` of the row).
- A `QOD_ADMIN_KIND` other than `admin` (any case, surrounding spaces allowed) now refuses boot,
  naming the setting: the seeded accounts have no tenant, so only kind `admin` makes them
  superusers.
- A tenant-less account whose kind is not `admin` (one seeded with `QOD_ADMIN_KIND=user`, one
  created with `qod user create --superuser` on an earlier release, which sent kind `user`, or a
  superuser demoted earlier) loses data access with this release. Its refusal reads like an
  unknown user, and the WARN line naming the reason is below the default ERROR log level. Find
  such accounts before upgrading, on the control-plane database, with
  `SELECT username, kind FROM qodstate_user WHERE tenant IS NULL AND lower(kind) <> 'admin'`,
  and set the kind of each one that should stay a superuser back to `admin`.
- Fleet: upgrade the servers (`qod fleet join`) with the manager, then remove `QOD_S3_*`,
  `QOD_AZURE_*` and `QOD_GCS_*` from every fleet server, which now ignores them (Changed below). A
  server on an earlier release does not read the store keys the manager now sends, and a server of
  this release takes none from an earlier manager. Set `QOD_FLEET_NODE_S3_ENDPOINT` on the manager
  where servers reach the store at another address than the manager, and give every HA replica the
  same `QOD_S3_*`.
- Local runtime: a pool that sets `cpu` or `memory` now gets them as its nodes' DuckDB `threads`
  and `memory_limit` (Changed below), from each node's next start. Such a pool used to get every
  core and 80% of the host's memory, so its nodes can now be much smaller. Before upgrading, list
  those pools on the control-plane database with
  `SELECT tenant_db_id, name, cpu, memory FROM qodstate_pool WHERE cpu <> '' OR memory <> ''`,
  and clear the ones that should keep the host's size (`qod pool set-resources --cpu '' --memory
  ''`) or set the size they should have. A `SET threads` or `SET memory_limit` in the database's
  or the pool's `initSql` still wins.

### Security

- **Names compare as DuckDB binds them, folding ASCII letters only.** DuckDB folds identifier case
  for `A`-`Z` only, so `"Clés"` and `"clÉs"` are two tables one schema can hold. The gateway folded
  every cased letter, so a name holding a non-ASCII letter could be matched to the wrong object:
  a holder of column or row policies could read a masked column unmasked, or copy masked values
  or filtered rows into a table of their own, and a grant could cover a second table spelled
  with another case. CTE scoping, column and table bindings, grants, the `system` and `temp`
  catalog rules, column and row policies and the metadata filter's schema checks now all compare
  names that way. ASCII names behave exactly as before.
  - A column policy or row policy spelled with another case of a non-ASCII letter than its
    object's (`"CLÉS"` for the table `"Clés"`) no longer masks, denies or filters it: it fails
    open, so check such rows before upgrading (Upgrading above). A grant so spelled no longer
    grants (it fails closed). Boot reports each stored row whose names hold such a letter.
  - An OPA tenant's input now carries catalog, schema, table, column and secure view names folded
    as DuckDB folds them (`"SECRET_ÉTÉ"` arrives as `secret_ÉtÉ`, formerly `secret_été`); a Rego
    rule written against the old lowercased form must be updated.
- **Several column policies on one column: a deny wins, a policy naming the table beats a
  wildcard one, and two different masks are refused.** The policy applied used to depend on the
  order of roles and of the tables a statement named, so a weaker policy could apply in place of
  a deny or a stronger mask. A column two different masks still cover is now refused with
  `conflicting column policies on <table>.<column>`; give the column one mask, or a deny.
  A column covered by both a wildcard mask and a named mask can now also be refused when it is
  read through a derived table or a CTE, or by a correlated subquery whose unqualified column
  binds to the outer table; give such a column one mask.
- **A tenant-less account that is not a superuser no longer reaches data.** A superuser demoted to
  `kind user` left the management plane but still connected to every pool as a superuser, over
  FlightSQL and the native front door (`superuser=true` and the password) and through a personal
  access token on `/mcp`, bypassing grants, row and column policies. The handshake now binds a
  tenant-less row only when its kind is `admin` and refuses any other as an unknown user, logging
  the reason at WARN. A superuser's session already open when its row is demoted, disabled or
  deleted is refused on its next statement on the replica that made the change, and on another
  replica once that one has seen the change, through its NOTIFY or its periodic snapshot refresh.
- **A module's public path prefix, and the core's exact public paths, are matched on whole path
  segments.** They were matched on the decoded path, where an encoded `/` (`%2F`) inside a segment
  reads as a separator, so `/api/hosted-test/ping%2Fx/secret` passed as under the public prefix
  `/api/hosted-test/ping`, and `/api/auth%2Flogin` as the public `/api/auth/login`, each reaching
  a module route capturing that segment (such as `/api/hosted-test/{id}/secret` or `/api/{x}`)
  with no credential. An encoded `/` can no longer carry an anonymous request onto a public path;
  every other path is answered as before. The allowlists of signed-in non-admin and staff callers,
  and the disabled-tenant logout exception, are now matched the same way: `GET /api/auth%2Fwhoami`
  from such a session reached a module route shaped `/api/{x}`. The URL tenant check and the SCIM
  bearer transport are now matched the same way: `/api/catalog%2Ftenant/<own>/x?tenant=<other>` was
  checked against `<own>` and never the `?tenant=` it carried, and `Authorization: Bearer` was taken
  as a credential on `/api/scim%2Fx`, each reaching a module route made of captures. Boot now also
  refuses a module public prefix that is empty or not absolute; holds a segment that is empty (a
  trailing `/` included), `.`, `..` or not made of `[A-Za-z0-9._-]`; is `/api` itself or one
  segment under it (such as `/api/webhook`); lies under a core API segment or under another loaded
  module's name; or, outside `/api`, lies under none of the module's own static mounts (a root
  mount covers none).
- **A proxy URL's password no longer reaches a statement's error** (#287). Nodes and the
  manager's DuckLake initializer put a proxy URL holding a user and password
  (`HTTPS_PROXY=http://user:password@proxy:3128`) in DuckDB's `http_proxy` whole. DuckDB stores
  that, then refuses it at the first HTTP request with an error quoting the value, so a statement
  that read over HTTPS or S3 answered whoever ran it with the proxy password, and every request
  through the proxy failed. Both spawn scripts and the initializer now set `http_proxy` to the host and port
  and the user and password, percent-decoded, in `http_proxy_username` / `http_proxy_password`,
  which DuckDB sends as the proxy's credentials. Restart every node to apply it.
- **`deploy/host/install.sh` no longer puts the values of `/etc/qod/qod.env` on a command line**
  (#282). Its download run got them as arguments of `env` under `runuser` (or `sudo`), which
  waits for the whole download, so any local user could read a proxy password in `HTTPS_PROXY`
  with `ps` while it ran, though `qod.env` is mode 0600. They now go through a file only the
  service user reads, deleted once read. `qod start --download-only` likewise hands DuckDB the
  proxy on its standard input instead of `-cmd`, with a proxy URL's user and password as
  `http_proxy_username` / `http_proxy_password`, which DuckDB sends to the proxy. It used to get
  them inside `http_proxy`, which DuckDB refuses (`Failed to parse http_proxy ... into a host and
  port`), so a proxy URL holding a user and password failed every extension download.

### Changed

- **The local runtime sizes nodes from the pool's `cpu` and `memory`**, as the fleet runtime does:
  `cpu` becomes DuckDB's `threads` (rounded up, at least 1) and `memory` its `memory_limit` (at
  least 64 MiB), set before the database's and the pool's `initSql`. A pool that sets neither keeps
  DuckDB's defaults. A pool moved from the local runtime to fleet no longer changes size.
- `qod user create --superuser` now creates an account of kind `admin`. Earlier releases created
  kind `user`, which was not a superuser on the management plane.
- **One Docker image for every role.** `starlakeai/quack-on-demand` now also runs a fleet server:
  `docker run starlakeai/quack-on-demand worker` (compose `command: [worker]`) runs `qod fleet
  join` with the same environment the worker image took. No argument, or `manager`, runs the
  manager as before; any other argument goes to the jar. `deploy/docker/fleet-worker` is gone and
  `starlakeai/quack-on-demand-worker` is now that image in its worker role, published for two more
  releases: move fleet servers to `starlakeai/quack-on-demand` with `command: [worker]`.
  `deploy/docker/docker-compose.fleet.yml` runs its workers that way. The image needs nothing from
  the network and nothing writable at run time: it ships every DuckDB extension a node or the
  manager loads (avro included, which every node start installed; ducklake, postgres_scanner and
  httpfs for the manager's own DuckDB) and `qod-node` at `/opt/qod-node` (`QOD_NODE_BIN`), which
  `qod fleet join` no longer unpacks into `~/.cache`. It carries the `qod` CLI without the
  dependencies of `qod sql` (pyarrow and the ADBC driver). The manager runs with
  `-XX:+ExitOnOutOfMemoryError` ahead of `JAVA_OPTS`, so a heap OOM ends the JVM and the restart
  policy applies.
- The bundled compose file's manager `stop_grace_period` is 75 s, as its comment said: at 30 s
  Docker killed the manager halfway through its 60 s drain.
- A failed DuckLake pre-init on the manager (its catalog's Postgres unreachable, an extension its
  DuckDB cannot install or load) is now an ERROR and a boot PROBLEMS entry (`catalog NOT initialized
  by the manager`), retried before reconcile passes every 1 to 15 minutes until it succeeds.
  Before, it was a WARN the default log level hid, never retried until the next boot, and the
  database's nodes attached its catalog unmigrated and without the dataPath and encryption checks.
- **Fleet servers need no storage keys: the manager sends its default-store credentials in the
  assignment** (#285), as a Kubernetes pod gets them in its Secret. For a node whose database has
  no store of its own, each heartbeat reply carries the manager's non-empty
  `QOD_S3_ACCESS_KEY_ID`, `QOD_S3_SECRET_ACCESS_KEY`, `QOD_AZURE_CONNECTION_STRING`,
  `QOD_GCS_KEY_ID` and `QOD_GCS_SECRET` as `storeSecrets`, which `qod fleet join` writes as the
  node's secret files, and its `QOD_S3_ENDPOINT`, `QOD_S3_REGION`, `QOD_S3_URL_STYLE` and
  `QOD_S3_USE_SSL` as `storeEnv`, laid over the node's environment. Before, every server needed
  the manager's keys in its own environment, one `/proc/<pid>/environ` away from its nodes, or the
  first Parquet read failed with HTTP 403 while `count(*)` still answered from catalog
  statistics. `qod fleet join` no longer reads `QOD_S3_*`, `QOD_AZURE_*` or `QOD_GCS_*` from its
  environment and prints one WARN at start naming any it still holds, never their values.
  `QOD_FLEET_NODE_S3_ENDPOINT` (`quack-on-demand.fleet.nodeS3Endpoint`) replaces
  `QOD_S3_ENDPOINT` in the assignment, for servers that reach the store at another address than
  the manager. The keys are not stored in the control plane: every HA replica answers from its own
  environment, so every replica must hold the same `QOD_S3_*` (as the DuckLake init already
  requires). A rotated key reaches a server on its next heartbeat, but a running node keeps the
  secret it started with until it restarts, as on Kubernetes. The keys ride the plain-HTTP
  heartbeat reply, as the node token and node key do, so the private network fleet mode requires
  still applies. `deploy/docker/docker-compose.fleet.yml` sets them on the manager only.

### Added

- **Signed images, with an SBOM.** Every release and snapshot of `starlakeai/quack-on-demand` (and
  of `quack-on-demand-node` and the `quack-on-demand-worker` alias) is signed keyless with cosign
  by its GitHub workflow and carries an SBOM and SLSA provenance as attestations; the workflow's
  summary records each platform's compressed size. Verify one with `cosign verify
  starlakeai/quack-on-demand:<tag> --certificate-oidc-issuer
  https://token.actions.githubusercontent.com --certificate-identity-regexp
  '^https://github.com/starlake-ai/(qod|quack-on-demand)/\.github/workflows/(release|snapshot)\.yml@'`.
  `deploy/host/container/install.sh` and `switch.sh` run that check when `cosign` is installed and
  refuse an unsigned image (`--no-verify` for one you built).
- **One host as containers: `deploy/host/container/`.** `install.sh --version V --settings FILE`
  installs the manager and its fleet workers from the one image on one Linux server under systemd:
  host networking, read-only containers with their own limits, the worker count and size from the
  host's CPU and RAM (or `--workers N --worker-size 4cpu,16g`), one spill folder per worker, an
  external PostgreSQL or a bundled one (`--postgres bundled`, preview), object storage or a
  filesystem data path (`--data-dir`), a self-signed certificate until the host's own replaces it.
  It refuses a host or a size that breaks a sizing rule, naming it, and ends with
  `smoke-test.sh`. `qod-host status|scale|backup|uninstall` runs it after that: `scale` adds
  workers, removes free ones (never the last spare; `--remove NAME --move` retires a worker that
  runs a node, restarting the node elsewhere first) and resizes them one at a time so a pool with
  two nodes keeps serving. `switch.sh VERSION` changes release after a control-plane dump and
  refuses a rollback across a one-way release unless `--restore-backup` restores the dump taken
  before it. `qod-health.timer` restarts a container Docker reports unhealthy. The native
  single-host layout of `deploy/host/` is unchanged.
- `qod healthcheck manager` and `qod healthcheck worker`, the image's container healthchecks: exit
  0 when the manager's `/ready` answers 200, or when `qod fleet join` runs and its heartbeat loop
  ran within three waits (at least 60 s; it records each attempt in `heartbeat.json` in its state
  directory), whatever the manager answered: a manager that is down or hung leaves its workers
  healthy, as restarting them would only kill their nodes. They read no profile.
- `qod fleet join --spill-dir DIR` (`QOD_FLEET_SPILL_DIR`): at start, removes the spill folders a
  node of an earlier run left in this server's own spill directory, as a node killed with its
  container leaves its folder behind. Only for a directory no other server shares. `--qod-node-bin`
  now also reads `QOD_NODE_BIN`, and `--spawn-script` (`QOD_SPAWN_SCRIPT`) names a pre-installed
  spawn script.
- **Platform staff roles for modules.** A superuser can create tenant-less `staff` users and give
  them platform roles, named bundles of the permissions that manager modules declare
  (`qod platform permission list`, `qod platform role create`, `qod user create --kind staff
  --platform-role NAME`, the console's Settings > Staff page). A staff user signs in through the
  system login and reaches only the module routes its permissions allow: no tenant, pool, node or
  user in core, and no data. Revoking a role or disabling the user takes effect on the next
  request. Modules declare `permissions`, `staffPathPrefixes` and `consolePages` and check a caller
  with `ManagerContext.platformCallerOf`; the manager refuses to boot on a malformed declaration.
- **Module pages in the admin console.** A module's page appears in a Platform section, at
  `/ui/x/<module>/<page>`, for superusers and for staff holding its permission, inside the console's
  layout and session (console page contract 1).

### Fixed

- `pool/create` with a pool name another database of the tenant already uses answers `409
  pool_name_taken`, naming the pool, instead of `500 start_failed`. Pool names are unique per
  tenant; nothing is written.
- A node that dies while it runs a statement (an OOM kill, a crash) no longer reaches the client as
  `INVALID_ARGUMENT ... permanent failure: HTTP/1.1 header parser received no bytes`. A connection
  the node closes with no answer is a lost node, as a refused connect is: a lone read is retried on
  another node of the pool (or answers `UNAVAILABLE`, retryable), and any other statement answers
  that its outcome is unknown.
- **`deploy/host/install.sh` hands `SSL_CERT_FILE` of `/etc/qod/qod.env` to its download run**
  (#280), so a proxy that re-signs TLS with a company CA no longer fails the download of the jar,
  the Java runtime and DuckDB. The file replaces the default CAs, so it must hold the public ones
  too, and must be readable by the service user; `deploy/host/README.md`, "What needs the
  network", says which download reads what.

## 0.14.1

### Upgrading

- Enable, before upgrading, every disabled tenant still in use. From this release a disabled
  tenant is fully inert: at the first boot its pools' nodes stop and none starts, its users can no
  longer sign in, their console sessions and personal access tokens are refused, and its open
  FlightSQL and native Quack sessions are refused on their next statement. Only a superuser can
  enable it again.
- If an upgrade agent runs `deploy/host/install.sh` through sudo with a rule that allows any
  argument, narrow the rule to the version argument (`deploy/host/README.md`, "An upgrade
  agent"): `install.sh` now takes `--wheel FILE`, which chooses code that runs as root.

### Changed

- **A disabled tenant is fully inert, and only a superuser disables or enables one.** Until now
  disabling a tenant (`tenant/setDisabled`, `qod tenant set-disabled`, the console's toggle, the
  MCP tool) only refused its new FlightSQL and native Quack connections: open ones kept running,
  its users kept signing in to the console and using their tokens, and its pools kept their
  nodes. Now, while a tenant is disabled:
  - its open FlightSQL and native Quack sessions are refused on their next statement, as the flag
    moves the tenant's policy version (Liquibase `0060`);
  - its users' password and SSO logins answer `403 tenant_disabled`, their console sessions are
    refused everything but signing out with the same answer, and their personal access tokens
    resolve to nothing on REST, MCP, SCIM and the REST data edge;
  - its pools' nodes are stopped, each pool keeping its own settings, and none starts: a pool
    create or scale-up answers `409 tenant_disabled`, a resume or node restart fails, and a
    maintenance run due meanwhile is failed with that reason; the pool list says why in each
    pool's `statusDetail`;
  - superusers keep full access to it.
  Enabling it brings every pool back as it was. Nothing is deleted. Tenant admins could disable
  their own tenant before; that is now `403 superuser_required`, and the console's toggle is
  greyed out for them. Residual: an admin of several tenants, one of them disabled, can still
  manage that one through the management API.

- **Deployment files moved under `deploy/`.** The Helm chart is now at
  `deploy/charts/quack-on-demand/` (kind rig: `deploy/charts/quack-on-demand/local-stack-k8s/`),
  the image Dockerfiles at `deploy/docker/{quack-node,fleet-worker,starflow}/`, and the compose
  files at `deploy/docker/docker-compose.yml` and `deploy/docker/docker-compose.fleet.yml`, and
  the Prometheus and Grafana files (dashboards, provisioning, the standalone stack) at
  `deploy/observability/` (`docker compose -f deploy/observability/docker-compose.yml up -d`). The
  manager's `Dockerfile` stays at the root. `scripts/docker/run-docker-compose.sh` and
  `stop-docker-compose.sh` are unchanged to use. Without them, run Compose from the repository
  root as `docker compose --project-directory . -f deploy/docker/docker-compose.yml ...`: the
  flag keeps the bind mounts (`./pgdata`, `./ducklake`, ...), `.env` and the project name at the
  root, so an existing stack keeps its containers and data. The published OCI chart
  (`oci://ghcr.io/starlake-ai/charts/quack-on-demand`) and the images are unchanged.
- **Deleting a tenant or a database asks for its name to be typed, in the CLI and in the
  console.** `qod tenant delete` and `qod database delete`, run on a terminal, print what goes
  with the delete and send nothing unless the name is typed back (surrounding spaces aside, case
  included); without a terminal (a script, an agent, CI) they ask nothing, as `NUKE=1` does, and
  no flag or variable skips the question on a terminal. In the console the OK/Cancel boxes of
  both deletes are now a dialog whose Delete button stays off until the name is typed; a
  DuckLake database's "purge managed object storage now" question is a checkbox in it, unticked
  by default, and a refused delete (pools still running) is shown in the dialog. The REST API and
  the MCP tools are unchanged.

### Added

- **`QOD_TENANT_DELETE_ENABLED=false` turns tenant deletion off** (`quack-on-demand.tenantDeleteEnabled`,
  default `true`). `tenant/delete`, through REST, MCP, `qod tenant delete` or the console, then
  answers `403 tenant_delete_disabled` to everyone, superusers included, after the usual tenant
  scope check, and audits the refusal; disable the tenant instead. Tenant responses carry
  `deleteEnabled`, and the console greys out its delete button with the reason. Databases, pools
  and users can still be deleted one by one.
- **`deploy/host/install.sh VERSION --wheel FILE [--sha256 HEX]` installs a wheel the caller
  already checked.** A caller holding a trusted record of the release (the wheel's name and sha256
  from a signed manifest) can now have exactly those bytes installed: FILE must be named
  `qod-VERSION-*.whl`, a sha256 other than HEX is refused before anything is written, and pip
  installs a copy made inside the new version's folder and checked again, so the file cannot change
  between the check and the install. pip still resolves the dependencies from the index. A version
  already installed is left as it is and FILE is not used. Whoever may pass `--wheel` chooses code
  that runs as root during the install, so the README's sudo rule for an upgrade agent now allows
  the version argument alone (#264).

### Fixed

- **Deleting a tenant deletes its users.** `tenant/delete` removed the tenant row, its databases,
  roles, groups, pool grants and locations, and left every user of the tenant in `qodstate_user`,
  with their personal access tokens and S3 credentials. A tenant created again under the same name
  then got those users back, with their passwords and tokens. The users now go in the tenant row's
  own transaction, so a refused delete keeps them; creating a tenant first removes users an earlier
  delete left under its name, which is also what clears users a delete of an earlier release left
  behind (#265).


## 0.14.0

### Upgrading

- Restart every node after upgrading, and upgrade the node image and fleet servers with the
  manager. A node of an earlier release ends no outage with the marker this release checks (see
  the authorization entry under Fixed), so until it restarts each real authorization outage on it
  (a slow or unreachable replica, a 503) reads as a permanent denial instead of a retryable
  `UNAVAILABLE`.

### Added

- **Each release states its upgrade path and whether it rolls back without a restore, and the
  manager enforces both at boot.** `release.json` and the release notes now carry
  `min_from_version` (the oldest release that upgrades directly to it), the manual steps of every
  release after it, `rollback_without_restore`, and what makes a rollback one way, from
  `src/main/resources/release/upgrades.json`. A manager refuses to start when the control plane was
  last run by a release older than its `min_from_version`, naming the release to go through, and
  when a newer release changed the schema one way, naming the changesets it does not know and the
  restore to run, instead of failing later on a missing column. Liquibase `0059` adds the
  `qodstate_release` table these checks read. Only releases from this one on check: an earlier
  one booted on a newer schema still fails as before. `release_manifest.py --check-pins` refuses a
  changelog file no release lists, and a drop, rename or type change in a release that says it
  rolls back (#221, #222, #223).
- **A read-only REST data edge serves tables and views as HTTP resources.** HTTP-only tools
  (n8n, Zapier, a spreadsheet import, a cache) can now read governed data without a driver or SQL.
  `QOD_DATA_EDGE_ENABLED=true` (config block `quack-data-edge`) serves four `GET` endpoints on the
  manager port (`:20900`, plain HTTP like the rest of the manager; TLS is the reverse proxy's) under
  `/data/v1/tenant/{tenant}/database/{db}`: `/schemas`, `/schemas/{s}/tables`,
  `/schemas/{s}/tables/{t}` and `/schemas/{s}/tables/{t}/rows`, answering JSON (an array of
  objects, exact decimals) or CSV (RFC 4180) by `format=` or `Accept`. `/rows` takes `select`,
  column filters (`eq`, `neq`, `gt`, `gte`, `lt`, `lte`, `like`, `ilike`, `in`, `is`, each
  negatable with `not.`), `order`, `limit`/`offset` and, on DuckLake tables,
  `asOf`/`asOfTag`/`asOfTs`; a DuckLake table page carries `X-QoD-Snapshot`, the snapshot it was
  read at (left out when a write committed while a page at the current state was read), and
  sending it back as `asOf` keeps paging stable under concurrent writes. Only `asOf*` pins a
  read to a snapshot. Views carry no `X-QoD-Snapshot` and answer `asOf*` with
  `400 invalid_selector`. Each request becomes
  one `SELECT` through the same routed executor as MCP `run_sql`, so grants, row and column
  policies, pool permissions, audit and statement history (origin and OPA `client.edge`
  `rest-data`) and metering apply unchanged; the schema probe (`SELECT * ... LIMIT 0`) is recorded
  only when refused (history `denied` and a `data-denial` event, as FlightSQL's). Until the probe
  has seen the object, every refusal is the same `404`: a database with no pool, a pool the
  token's `pools` axis excludes, the database's kind, a view and a snapshot selector included. An
  object the caller may not
  read answers the same `404` as a missing one, and so does a table holding a column under a deny
  policy, which the probe cannot read (the table listing still names it). A reserved parameter
  name in any case with a filter-shaped value (`limit=eq.5`, `Format=not.eq.x`) answers
  `400 reserved_column`. Credentials are personal access tokens only (never the static API
  key, the session cookie, Basic or a password, only `Authorization: Bearer`; a superuser token is
  refused): a token with no `tools` restriction
  may use the edge, and one restricted with `qod auth pat create --tool ...` must list the reserved
  name `rest`. Rows are capped by `min(limit or QOD_DATA_EDGE_DEFAULT_LIMIT (1000),
  QOD_DATA_EDGE_MAX_ROWS (100000), the token's maxRows)` and bodies by
  `QOD_DATA_EDGE_MAX_RESPONSE_BYTES` (16 MiB, at most 64 MiB, cut at a
  row boundary), and the pages in flight share a fifth of the heap (past it a request waits up to
  its statement bound, then answers `503 edge_busy`),
  with `X-QoD-Truncated` when a server or token cap cut the page; each statement, the reading of
  its `/rows` page from the node included, is bounded by
  `min(QOD_DATA_EDGE_STMT_TIMEOUT_SEC (90 s), the token's stmtTimeoutMs)` (504), and a hibernated pool
  that does not resume within `PROXY_RESUME_HOLD_TIMEOUT_SEC` answers `503 pool_resuming`, as does
  a request to a cold pool that the edge's own wait cuts short. Boot refuses a
  `QOD_DATA_EDGE_STMT_TIMEOUT_SEC` that does not exceed the resume hold. Every `503` carries
  `Retry-After`. CSV values are written as stored, with no spreadsheet formula escaping, and
  `X-QoD-Snapshot` shows any reader of a DuckLake database when it was last written to.
  Schema and table segments take any name DuckDB can hold (`order-items`, `2024_sales`), so every
  listed object is readable, and a filter value the column's real type rejects (a malformed UUID,
  whose column the probe sees as text) answers `400 invalid_filter` rather than `502`. A principal
  under a column or row policy reads a table at a snapshot only when the table, under that name,
  has always been the same table with the same column names, and never a view's: those policies
  match today's names, so a table or column renamed, dropped or recreated since is refused, in
  every statement kind and on every door; on the data edge such an `asOf*` read, sending
  `X-QoD-Snapshot` back included, answers `400 invalid_selector` saying to read without `asOf*`,
  not the `404` of an object the caller cannot see. A `/rows` request with no `select` reads `*`, so a
  column whose name holds a dot or a quote no longer refuses its table to a principal whose
  policies are on other tables, nor, since #238, to one holding a column policy on that table.
  Responses are `Cache-Control: private` with `Vary:
  Authorization, Accept`, and cacheable for five minutes only when pinned to a snapshot. The
  endpoints are in the OpenAPI document under the `rest-edge` tag. The Helm chart gains
  `dataEdge.enabled` (off by default, `QOD_DATA_EDGE_ENABLED`); the edge needs no Service, port or
  NetworkPolicy rule of its own. Every request under `/data/` is answered by the edge, a 404
  included, so `/data/../api/...` never reaches a manager route; requests elsewhere go to the
  manager as before. At most `QOD_DATA_EDGE_MAX_CONCURRENT_REQUESTS` (256) edge requests are
  answered at once (past it `503 edge_busy`), so data traffic cannot take all of the manager
  listener's work; its connections count against the manager port's `QOD_REST_MAX_CONNECTIONS`.
  To publish the edge, put a reverse proxy in front of the manager port that exposes only the
  `/data/` prefix and keeps the admin API, the console, `/mcp`, `/health`, `/ready` and `/metrics`
  internal; the README's "Exposing the data edge" gives an nginx configuration (data routes only,
  `GET` only, no `Cookie`, dot segments and encoded slashes refused) and the matching rule for
  AWS ALB, GCP, Azure and a Kubernetes Ingress. Callers inside the network bypass the proxy, and a
  NetworkPolicy cannot tell `/data/` from the admin API on the same port. There is no per-client
  rate limit, authentication throttle or per-user concurrency cap: the proxy must rate-limit
  per client and per `Authorization` value. With no `pool` named, a request goes to a pool the caller may use: among the
  database's pools, those the token's `pools` axis allows and, when several are left, the first the
  FlightSQL handshake admits the caller to. A UUID, JSON or ENUM column is pattern-matched, range-filtered
  and ordered as the text it is shown as (`like` and range filters work on a UUID, an ENUM sorts
  alphabetically), while `eq`, `neq` and `in` compare the column itself, so a UUID matches in any
  case and its filter keeps file and row-group pruning; a
  TIME WITH TIME ZONE on the local time it is shown as, and `TIME_NS` at nanosecond precision;
  `TIMESTAMP_S` and `TIMESTAMP_MS` filters refuse more fraction digits than the type holds;
  `is.null` applies to every column; `TIME '24:00:00'` is served.
- **The token form picks tools from a list, and minting refuses a tool name that does not exist.**
  `GET /api/auth/pat/tools` (and `qod auth pat tools`) lists every name valid on a token's `tools`
  axis, for any signed-in caller: each MCP tool with its group (`data`, or `admin` for a tool only
  an admin-owned token is offered), whether a read-only token keeps it, and a short description,
  plus the reserved `rest` (the REST data edge). The list is the same whether or not MCP is
  enabled. `POST /api/auth/pat/create` now answers `400 unknown_tool`, naming the unknown entries,
  for a `tools` list holding a name outside it, from a session or a PAT alike (before, a typo
  minted a token that silently reached less than asked); tokens already minted are not
  re-checked. On the profile page the free-text Tools field becomes three dropdowns (Data tools,
  Admin tools, Other surfaces), each with Select all and Clear; nothing ticked still leaves the axis unrestricted, and a token
  narrowed to MCP tools without `rest` is flagged as one that will not reach the REST data edge.
- **A single Linux host can keep several releases installed and switch between them offline
  (#220).** `qod start --version X --download-only` downloads and checks everything a start of X
  needs into the user's cache (the jar and its sha256, a Java runtime when none is installed,
  DuckDB with its pinned sha256, the DuckDB extensions nodes install, and qod-node.exe on
  Windows), prints where, and starts nothing. A later `qod start --version X` with all of that
  cached makes no network request: a pinned start no longer asks PyPI whether a newer qod exists
  (its advice to upgrade the CLI alone would part the CLI from the jar it runs). The new
  `deploy/host/` holds `install.sh VERSION` (the qod CLI of that release in its own virtualenv
  under `/opt/qod/versions/`, then the download-only run as the `qod` user), `switch.sh VERSION`
  (refuses a version not installed, writes the pin `/etc/qod/version.env`, restarts) and
  `qod-manager.service`, which runs the pinned version's CLI with the pinned jar, so the two
  always move together. Switching, and switching back, is then "write the pin, restart", with no
  unit edit and no network; only the install needs the network. `deploy/host/README.md`
  describes the layout.
- **The Docker images check every DuckDB archive they download before unpacking it (#230).** The
  manager, node and fleet worker images unpack the DuckDB CLI and libduckdb only when
  `sha256sum -c` matches the digest the Dockerfile pins for that release and architecture, the
  same digests the qod CLI checks, and a `DUCKDB_VERSION` build arg with no pinned digest fails
  the build. `release_manifest.py --check-pins` refuses a Dockerfile digest or `DUCKDB_VERSION`
  default that disagrees with the qod CLI's, so a DuckDB bump updates the digests in
  `launcher._DUCKDB_SHA256` and in the three Dockerfiles together.

### Fixed

- **A node refusal that reads like an authorization outage is booked as a denial.** A node's
  refusal can quote text from the statement after `QoD: `, so a statement could be refused with
  a message starting `authorization unavailable, retry`. The gateway took that for a retryable
  outage: the refusal got no `denied` history row and no `data-denial` audit event. Nothing was
  read or written past the refusal. qod-node now ends a real outage with a marker
  ` (qod-retry <nonce>.<mac>)` bound to the statement's session handle and the node's key, and the
  gateway treats the text as an outage only when the marker verifies for that statement on that
  node, then strips it; anything else is a denial (Flight `UNAUTHORIZED`). An authorization
  request larger than the verdict listener takes (1 MiB) and one the listener refuses as malformed
  (400) are now denials too, not retryable outages (#247).
- **A holder of a column policy can read a table that has a column whose name holds a dot.** To
  apply the mask the column rewriter expands `*`, and it printed such a column (`"a.b"`) as `a.b`,
  which DuckDB reads as column `b` of a table `a`: the statement failed to bind (on the REST data
  edge the table answered the `404` of a missing object), and over a join with a table named `a`
  it could read that table's `b`. The expansion now prints it qualified by its table
  (`dotted."a.b"`), which parses back as that one column, on every door, over a join too; a policy
  on the dotted column itself masks it. The fix is jsqltranspiler 1.17 (starlake-ai/jsqltranspiler#156),
  with JSqlParser 5.4.272, the version it pins, for the plain star, and the same qualified form in
  qod's own expansion of an aliased table's star, `EXCLUDE` and `REPLACE` (#238).
- **No REST route sees a path holding a `.` or `..` segment.** A request target such as
  `//data/../api/tenant/list` is read as the host `data` and the path `/../api/tenant/list`, which
  the API guard took as outside `/api` and handed to the routes with no credential. No route
  resolved dot segments, so nothing leaked, but the guard and the routes could read one path
  differently. Such a path now skips the API routes, with or without a credential, and answers
  404 (a module's static mount answers with its own 404 page, as before) (#239).
- **Stopping the manager lets its running statements finish.** `qod stop`, Ctrl-C or SIGTERM on a
  foreground `qod start` or `qod serve`, and `scripts/stop-jar.sh` signalled the manager and its
  nodes at the same moment, so the nodes died under the statements the manager's drain was waiting
  for (a FlightSQL client read `HTTP/1.1 header parser received no bytes`). The FlightSQL edge also
  cancelled every call still running 3 s into the shutdown, before the drain began. Now the manager
  gets SIGTERM first, alone: its FlightSQL edge refuses new calls while running ones finish and
  stream their results, for up to `QOD_DRAIN_TIMEOUT_SEC` (60 s), and the manager then stops its
  nodes itself. The stop prints that the manager is draining, waits for it to exit (the drain plus
  20 s), signals only the nodes still left, and kills after `FORCE_AFTER` as before. With nothing
  running the manager still exits within seconds; a long statement can make a stop take up to the
  drain plus 20 s, and a lower `QOD_DRAIN_TIMEOUT_SEC` shortens that. A second Ctrl-C on
  `qod start` still stops everything at once. Not covered: the native Quack front door (`:9494`) still closes its sessions when the
  drain starts, and Ctrl-C on a foreground `scripts/run-jar.sh` still reaches the nodes together
  with the manager (#221).
- **A column policy on a branch pool reads the branch's own columns.** It read the parent's, so
  for a user under a column policy a `SELECT *` on the branch left out a column added on the
  branch, and failed on a column renamed there.
- **A time-travel read under a column or row policy is checked against the catalog's latest
  commit.** The name-history answer was kept for 5 s, so a read right after a column rename could
  be admitted under the old names; it is now kept only until the next commit, and the check's
  metadata reads give up after 3 s and refuse the read rather than hold the statement.
- **One hung node no longer holds a statement that wakes its pool.** Each node's readiness check
  is waited for at most 5 s per poll round, so the statement goes to a node that answered. A
  check on a node that never answers then ends by itself after 5 s, closing its node connection.
- **A refused connect to a node names no node address to clients** (the manager log has it), and
  marks the node `unreachable`, not `statement_failed`, since nothing was sent; a refused session
  handle on a statement is reported as the probe reports it.
- **A node's HTTP error names no node address to clients either.** A node answering a status other
  than 200 reached FlightSQL, MCP and data edge clients as `HTTP 503 from Quack node at
  http://<host>:<port>/quack`; it now reads `HTTP 503 from Quack node`, and the manager log keeps
  the address.
- A user with a row policy on a table now reads it at the snapshot its time-travel clause names
  (`SELECT * FROM customer AT (TIMESTAMP => '...')`, `AT (VERSION => n)`), filtered, under the
  name-history rule of the data edge entry above. Until now the row filter dropped the clause, so
  the statement ran against the current snapshot and answered with no error. A time-travel
  spelling DuckDB does not take (`FOR TIMESTAMP AS OF`, `FOR SYSTEM_TIME AS OF`) is refused, and
  the refusal names that spelling rather than `AT (...)`.
- The same user is refused when they read that table with `TABLESAMPLE` or `USING SAMPLE`,
  or with a `PIVOT` or `UNPIVOT` written after it (`FROM customer PIVOT (...)`). Until now the
  sample or the pivot was dropped and every filtered row came back. To sample or pivot, wrap the
  table in a subquery: `FROM (SELECT * FROM customer) USING SAMPLE 10%`,
  `PIVOT (SELECT * FROM customer) ON ...`.
- A user whose system-catalog reads are filtered is refused the same way for a sample, a `PIVOT`
  or `UNPIVOT`, or `WITH ORDINALITY` on `information_schema.tables` (and its other filtered
  views) or a `duckdb_*()` catalog function. A subquery works around the sample and the pivot:
  `FROM (SELECT * FROM information_schema.tables) USING SAMPLE 10%`.
- Tables without a row policy for the user, and users without row policies, are not affected.

### Contributors

Thanks to the external contributors whose work ships in this release:

- [@tacchinia](https://github.com/tacchinia) (#194)
- [@Shindora](https://github.com/Shindora) (#227)

## 0.13.1

### Upgrading

- `QOD_MAINT_RUN_TIMEOUT_MIN` now caps a maintenance run's whole chain, from its start and
  waiting for its database's lock included, and the replica running it stops its node when the
  cap is reached, on a single manager too; before, it only bounded the time between two steps and
  a long step ran to its end. Its default rises from 60 to 240 minutes. Set it above the longest
  full maintenance chain of your largest database.
- During a rolling upgrade of an HA cluster, a maintenance run still executing on a replica of
  the earlier release can be failed as `stale` by an upgraded leader (the earlier release writes
  no liveness heartbeat during a step). No node is stopped for it, and the next cadence or
  threshold tick queues the run again.
- A database's `defaultDatabase` may only name the database's own catalog (its `catalogAlias`,
  else its `dbName`, else its name; `memory` for `kind=memory`), where its nodes resolve
  unqualified table names. `database/create` and `database/update` (REST, CLI
  `--default-database`, console, MCP) refuse any other value with `400 default_database_mismatch`.
  A manifest import keeps such a database and drops the value, logging one ERROR per database. A
  database stored with another value keeps working: the value is ignored, a manifest export leaves
  it out, and each boot prints one `WARN:` line for it. Clear it with
  `qod database update --default-database ''`. A `memory` database that pointed `defaultDatabase`
  at a federated alias names that catalog's tables by their alias (`fedpg.public.orders`).

### Added

- Each release publishes `release.json` beside its jar (#223): the jar, the `qod` files on PyPI
  and the Windows `qod-node` with their sha256, the Java major the manager needs, the DuckDB
  release and the sha256 of each DuckDB asset the CLI downloads, and the qod-node protocol. The
  jar, `qod-node-windows-*.exe`, the `qod` wheel and sdist and `release.json` carry a Sigstore
  build provenance attestation: `gh attestation verify <file> --repo starlake-ai/qod`.

### Changed

- A column mask or deny applies only to the table its catalog, schema and table name cover, as row
  filters already did: a mask on `client_a.claims.claim.member_no` no longer masks
  `client_b.claims.claim.member_no`, which it matched by table name alone (#201). A policy whose
  catalog or schema is `*` still covers every table of that name. When the table walk meets a
  construct it does not read, the rewriter keeps matching by table name for that statement.
- `qod start`, `qod serve` and `qod fleet join` check the DuckDB CLI and libduckdb they download
  against a sha256 the wheel pins per asset, before unpacking them, as they already did for the
  jar, the JRE and SeaweedFS (#223). A `DUCKDB_VERSION` naming a release the wheel pins nothing
  for is refused before any download: unset it, or unpack that release into the cache folder the
  error names.
- Under HA, DuckLake maintenance runs on follower replicas (#210). The leader still decides when a
  run is due, and takes a queued run only once it has waited `QOD_MAINT_LEADER_GRACE_SEC` (0, the
  default, means three `QOD_MAINT_TICK_SEC` ticks), so it runs maintenance only when no follower
  took it in time. `QOD_MAINT_MAX_CONCURRENT` is now a limit per replica. Maintenance metrics are
  recorded on the replica that ran the job: sum them across replicas. A single manager is
  unchanged. An HA deployment running a single replica waits out the grace on every run.
- A maintenance run whose replica stops responding is failed within three ticks (at least 60 s),
  and its `__maint` node is stopped, on Kubernetes and fleet servers; a stop that fails is tried
  again on every reaper pass until it succeeds (it was left running before, and the run was
  failed only after `QOD_MAINT_RUN_TIMEOUT_MIN`). `QOD_MAINT_RUN_TIMEOUT_MIN` now caps a run's total
  time from its start, waiting for its database's lock included, rather than the time between two
  steps.

### Fixed

- A principal holding a column policy can read two tables of the same name from different catalogs
  or schemas in one statement (`client_a.claims.claim a JOIN client_b.claims.claim b`, a `UNION ALL`
  of both, a subquery over one): each table is masked with its own columns, as when it is read alone
  (#201). Two shapes are still refused, with the rewrite to use: both tables in one FROM clause
  without aliases, and a column or star of such a table qualified by its schema or catalog
  (`client_a.claims.claim.member_no`).
- A principal holding a column policy can run `SELECT *` over a join of aliased tables
  (`FROM masterdata.ref.provider p JOIN client_a.claims.claim a ON true`): the star now expands to
  each table's columns qualified by its alias, where it named the table, which DuckDB refuses once
  the table has an alias (`Referenced table "provider" not found`) (#217). A star over a join with
  USING, NATURAL, SEMI or ANTI, or one that also reads a subquery or a table function, still fails
  with that error: list the columns instead. A star over a table whose alias holds a dot
  (`AS "x.y"`) is refused under column policies; it was passed through unmasked.
- Security (GHSA-f3pg-95vc-xw8g): a principal holding a column policy could read masked columns raw
  through an alias written after parentheses around a table (`SELECT * FROM (customer) AS z`, also
  `z.<col>`, `z.*`, in a join, a subquery or a CTE, and in a filter). The alias now names every
  table inside the parentheses, so such a statement is refused. Row policies were not affected.
- Security: row and column policies applied to the wrong catalog when a
  database's `defaultDatabase` differed from its catalog alias. The policy rewriters now qualify
  unqualified names with the catalog and schema the node resolves them in, whatever
  `defaultDatabase` says.

### Contributors

Thanks to the external contributors whose work ships in this release:

- [@Shindora](https://github.com/Shindora) (#218)

## 0.13.0

### Upgrading

- The manager needs Java 25 or later (it needed 21). The Docker image runs on Temurin 25. When no
  Java 25 is found, `qod start` and `qod serve` download a Temurin 25 JRE into a cache folder of
  its own (`<user cache>/qod/jre-25`); on Windows on ARM, which Temurin 25 does not cover, they
  download the Microsoft Build of OpenJDK 25. `scripts/run-jar.sh` and `run-jar.ps1` need
  `JAVA_HOME` or the `java` on `PATH` to be 25 or later. Starflow follows: `qod start
  --with-starflow` runs it on the manager's Java, and the Compose `starflow` image is on Temurin 25.
- A manager launched with `-cp` instead of `java -jar` passes `--enable-native-access=ALL-UNNAMED`
  and `--sun-misc-unsafe-memory-access=allow` itself, next to the two `--add-opens`, or JDK 25
  prints warnings at every boot.
- A database's `defaultSchema` and `defaultDatabase` must be plain identifiers, like
  `schemaName`: a create, update, manifest import or branch registration with another value answers
  `400`. A row stored earlier with one keeps serving, but any update to it, or a manifest import of
  it, must correct the value first.
- A personal access token minted with `verbCeiling: RO` is now read-only on admin REST and MCP too
  (see Breaking). Replace a token that administers QoD under `RO` with one without that ceiling.

### Breaking

- `verbCeiling: RO` means read-only everywhere (#197). Such a token gets every `GET` and the four
  reads exposed as `POST`, and anything else answers `403 token_read_only` and writes an audit row;
  it can no longer import a manifest or mint a child token. Over MCP it gets only the read-only
  tools (`McpRoutes.ReadOnlyTools`, `run_sql` included, which the ceiling already bounds); another
  tool reads as unknown.

### Security

- A management session presented on the data plane as a bearer (when `JWT_SECRET_KEY` equals the
  session secret) follows the session store: its own tenant or one it administers, and a superuser
  row only for a superuser's session (#198).
- Only a superuser sets or changes an Iceberg source's `credential_chain`: a tenant admin gets
  `403 superuser_required`. A stored source sent back unchanged is still accepted (#198).
- Kubernetes node pods no longer mount the service account's API token, and a pod template cannot
  turn it back on. Tokens projected for IRSA or workload identity are separate mounts and stay (#198).

### Added

- A browser login for JDBC drivers: `GET /api/auth/driver/start?port=&key=&state=[&tenant=]`
  is what a driver opens for `authenticator=externalbrowser` (the `qod-jdbc` wrapper around the
  Arrow Flight SQL JDBC driver). The manager signs the driver's loopback port, its ephemeral P-256
  public key and its state into the OAuth state, sends the browser to the tenant's own identity
  provider (its console SSO client) or, for a tenant without one, to the data-plane provider of
  the SQL-token page, and the callback then redirects to `http://127.0.0.1:<port>/qod/callback`
  with the `id_token` encrypted to that key (JWE, `ECDH-ES` + `A256GCM`). The IdP needs no new
  redirect URI, nothing is stored on the manager, and a login started for a driver mints no
  console session. A failure reaches the driver at once as `error=<code>`.
- The console says why a node is unhealthy: on the dashboard and the pool page its badge reads
  `unhealthy · <reason> · <how long>`, with the manager's one-line explanation on hover (and under
  the badge on the pool page). `/api/pool/list` and `qod pool list` carry it on each node as
  `unhealthyReason` (`unreachable`, `probe_lost`, `probe_refused`, `handle_refused`, `unenforced`,
  `local_files_on`, `probe_error`, `statement_failed`, and `fleet_leftover` / `foreign_row` for a
  row another runtime wrote), `unhealthyDetail` and `unhealthySince`, and
  `lastProbeAt`, the health probe's last answer. The explanation is the manager's own text, never a
  node's error, since tenant admins read it.
- Hooks for a control plane connector (#197): manifest import and export take `mode=rbac&tenant=`,
  which replaces the tenant's custom roles and groups with the file's (built-ins, existing group pool
  grants and SCIM groups are left alone, and a file naming a SCIM group is refused);
  `GET /api/tenant/list` carries each tenant's `policyVersion`; the audit history takes an ascending
  `after` cursor, and its rows carry `patId`. The CLI gains `--mode`, `--tenant` and
  `--after`.
- `QOD_AUDIT_HANDSHAKE_FAILURES=true` (`telemetry.auditHandshakeFailures`, off by default) writes
  `auth.login.failure` for a refused FlightSQL or native Quack handshake: the front door, the user
  name as given, the tenant and pool, the client address and a fixed reason, never the credential; at
  most one row a minute per front door, address and user name (#211).
- The qod CLI tells you on stderr, in a terminal, when PyPI has a newer `qod`, with the upgrade
  command for how it was installed (`uv tool upgrade qod`, `uvx qod@latest`, `pipx upgrade qod`, or
  pip). It asks PyPI at most once a day; `QOD_NO_UPDATE_CHECK=1` turns it off (#206).

### Fixed

- A FlightSQL client that sends its identity provider's token on every call, as the Arrow Flight
  SQL JDBC driver does with `token=`, keeps one session: each call bound a session of its own, so
  the driver's first statement failed with "prepared statement handle does not belong to this
  session" (a token pasted from the SQL-token page included), and every call left a session behind
  for `QOD_SESSION_TTL_SEC`. Each call is still authenticated in full; a call with the same token,
  tenant, pool, realm and branch lands in the session the first one bound while it lives.
- A manager on the local runtime replaces the nodes of a row another runtime wrote against the same
  control plane (a fleet manager that ran before it): such a row carries no process id and named
  a server nothing runs any more, so its nodes stayed unhealthy forever. The replacement is logged
  at ERROR, naming the fleet server (or pod) and the address the row named.
- Column masks apply to a federated table, to a `duckdb-file` or `memory` database's tables and to a
  DuckLake table read from another schema: `SELECT v` and `SELECT *` were refused and only values
  inside expressions came back masked, and a mask on one table refused reads of tables it does not
  cover. Row filters on a federated table apply too. One known limit stays: a column-policy holder is
  refused one statement reading two tables of the same name from different catalogs or schemas (#204,
  #205).
- A DuckLake database attached under a custom `catalogAlias` gets its column list again, so column
  policies on it no longer refuse `SELECT *` (#199).
- A read refused while a FlightSQL client prepares it writes its `sql.denied` row and history entry;
  no Execute follows such a refusal, so it went unrecorded (#211).
- `qod serve` and `qod start` provision libduckdb for the JVM's architecture, not Python's: an x64
  JVM on Windows on ARM failed to load `quackwire.dll`. A cached library of the wrong architecture is
  downloaded again (#209).

### Changed

- The build runs on sbt 1.13.1 and JDK 25.
- The console's Workbench link is disabled for superusers, with the tooltip "Not available to
  superusers" (#193).
- JDK 25 prints no warnings at boot: the jar's manifest carries `Enable-Native-Access` for the JNI
  loads of libquackwire and libduckdb, and the image, `run-jar.sh`, `run-jar.ps1` and the qod CLI
  pass `--sun-misc-unsafe-memory-access=allow` for the `sun.misc.Unsafe` use of Scala's lazy vals,
  Arrow and Netty, which no manifest attribute covers.

## 0.12.2

### Fixed

- The manager boots on Linux distributions with a glibc older than 2.34 (Ubuntu 20.04, Debian 11, RHEL
  8 and its rebuilds) instead of refusing with ``version `GLIBC_2.34' not found``. The bundled `qod-node`
  and `libquackwire` for Linux were built on Ubuntu 22.04 and needed glibc 2.34 and 2.32; they are now
  built in a `manylinux_2_28` container and need at most glibc 2.28, which the release gate checks. The
  official `libduckdb` they load needs 2.25.

## 0.12.1

### Upgrading from 0.12.0

Back up the control-plane database: Liquibase `0057` runs at boot and makes a change of a
database's object-store keys move every tenant's policy version.

A database whose metastore names another Postgres server than QoD's own, with no login of its own,
stops connecting at the next node start or restart: QoD's login is no longer filled in there. Have a
superuser give it its own `pgUser` and `pgPassword` with `qod database update`, or leave `pgHost` and
`pgPort` out to use QoD's server. Hosts are compared as text: with the default `localhost`, a row naming
`127.0.0.1` counts as another server. A module calling `PoolSupervisor.createTenantDb` must recompile: it
now states `writerTrusted`, and with `false` it names no server and no path of its own, as a tenant admin.
Upgrade the node image and fleet servers with the manager, and restart every node.

Node ids and per-pool Secrets change form. A node keeps its stored id across every restart, and a new
slot takes the new form, `quack--<tenant>--<db>--<pool>--<index>`, so one pool can show both. On
Kubernetes a running pod reads its per-pool Secrets under their old names until the manager next starts it
(a container restart is not that), which moves it to the new ones, and the old ones go once no pod reads
them. Under HA, finish a rolling upgrade before stopping or deleting a pool on Kubernetes: a replica still
on 0.12.0 removes only the old names.

Two pools that already read alike come apart at the first boot: a node keeps its stored id, and a pool
left with no node row starts in the new form, on the fleet runtime once a server is free (the pair shared
one). On Kubernetes a running pod keeps reading the old-named Secrets, which can hold the other pool's
values, until the manager next starts it; a container restart is not that. Two pools of one database that
differ only by `_` and `-` (`eu-west`, `eu_west`) read alike in the new form too, and no restart ends it: on
the local and fleet runtimes a fresh slot takes the other's id again, and on Kubernetes each start writes
the per-pool Secrets both read. Recreate one under another name, and on Kubernetes then restart the other's
nodes.

qod-node now requires `--spill-dir` and `--node-dir` in serve mode, which this release's spawn scripts
pass. A `QOD_NODE_BIN` naming an earlier build, or a stale `native/qod-node/build`, fails every spawn
with `unknown option '--spill-dir'`: rebuild it, or unset `QOD_NODE_BIN` to use the bundled binary.

Console sessions minted by an earlier release no longer resolve: everyone signs in again, `qod login`
included. Personal access tokens are not affected.

### Breaking

- A console session carries the account kind under `kind`, and a session token without it is refused
  (it used to read a missing kind as `admin`). Sessions from an earlier release stop resolving; see
  Upgrading.
- An account's kind (`admin` or `user`) no longer works as a role or group name. A password login used to
  hold every tenant role and group literally named `admin` or `user`, by that name alone; it now holds only
  what its memberships grant, and the FlightSQL edge takes role and group names only from what an identity
  provider's token names. With the Starflow pairing, where the edge accepts a QoD console session as a
  bearer, that session yields no role and no group, whatever `QOD_AUTH_ROLE_CLAIM` names. Grant such a
  role or group through a membership where a user relied on holding it by name.
- A node whose superuser initSql sets `temp_directory` can stop at start where it started before:
  it now makes a folder of its own there (Added, below) and refuses the folder rather than spill
  elsewhere, with `cannot create the spill directory under <folder>: ...` naming the path at fault.
  It refuses:
  - an existing folder of the path, a symbolic link followed in it, or a folder or link on that link's
    real path, owned by a user other than root and the node's own: a group-writable folder shared with
    colleagues, an NFS export with `root_squash` that shows `nobody`, or a host folder bind-mounted
    into a rootless container or under `userns-remap`, where a host-root folder also shows `nobody`;
  - with a node running as root, a folder of the path owned by any non-root user;
  - a path that cannot be created (permission, a read-only filesystem, a component that is a file);
  - on Windows, any symbolic link, junction or mounted folder in the path;
  - a path holding a line break.

  Point `temp_directory` at a folder that root or the node's OS user owns all the way up, or drop the
  `SET` to keep the default spill folder.

- A new database or pool name may not hold `__` nor start or end with `_` (`400 invalid_name`). A pool
  name, which had no rule at all, is now 1 to 63 letters, digits, `_` or `-`, starting with a letter, not
  ending with `-` and holding none of `--`, `_-` or `-_`. A pool that reads the same as another of its
  database once `_` becomes `-` (`eu-west`, `eu_west`) is `409 pool_reads_alike`. Names that exist keep
  working, and a manifest import keeps importing them, with one ERROR per name; a fresh node of such a name
  takes a hashed id.
- A database holding complete keys of its own no longer blocks other tenants' users. Its data folder
  counts against the users of its own tenant only, for `400 scope_in_data_folder` and for a statement
  naming a URL there. **On a bucket tenants share, a user's own keys now reach another tenant's folder
  holding its own keys wherever the store allows them, for reads and writes, and the store's key
  permissions are what protects it:** give each tenant keys limited to its own prefix. Every other
  folder counts against every non-superuser as before: one QoD placed, managed storage and its branches,
  one signed with the manager's keys, a local path, one whose row holds partial keys, and one that
  stopped qualifying or was dropped within the last ten minutes. A location several folders cover is
  refused if any counts against the user. `409 data_path_taken` still judges every folder, whoever holds
  it.
- Only a superuser is shown QoD's own Postgres server. `/api/pool/list`,
  `GET /api/pool/{tenant}/{tenantDb}/{pool}/status` (which now reads its caller's credential),
  `/api/database/list`, the answers of `database create` and `update`, and MCP `get_pool_status`,
  `list_pools` and `list_databases` show anyone else no `pgHost`, `pgPort` or `pgUser` of a database on
  QoD's server, and nothing else the manager's defaults filled in, such as an inherited `schemaName`.
  A PAT follows its owner. A database on another server still shows its own. A superuser's answer is
  unchanged. A blocked pool's `statusDetail` tells them why it is blocked and leaves the fix out. A
  server failure or a conflict whose text names that host or user, or the port beside that host, reads a
  fixed text instead,
  with the same code, and the text goes to the manager's log. A tenant admin's `database update`
  leaves those keys out and they stay as stored; naming any of them is `403 superuser_required`
  whatever the value says, where sending them back unchanged was the way before.
- A new tenant's name holds letters and digits only and starts with a letter: `tenant/create` answers
  `400 invalid_id` to any other, an underscore included, for a superuser too. So does every path that
  creates a tenant through the supervisor: MCP, `qod serve`'s boot provisioning and a module's direct
  call. An existing tenant keeps its name and a manifest import brings any.
- Only a superuser names a Postgres server. A tenant admin's `database/create` and `database/update`, on
  REST and MCP, answer `403 superuser_required` with nothing written when they would add, change or
  remove `pgHost`, `pgPort`, `pgUser`, `pgPassword` or `dbName` on any row (the `dbName` of a
  `duckdb-file` database names a catalog in its file and stays free). The row is what is judged: an
  update's metastore replaces the stored one, so it sends these back as the row holds them, with a
  password left out, and may then change anything else, on every row. There is no exception for rotating
  the password of a database on another server: a superuser does that. A password sent counts as a change
  whatever it says. `GET /api/database/metastore-defaults` and MCP `metastore_defaults` answer only a
  superuser, and the console stops offering these fields to anyone else. A database's Postgres server is
  trusted as far as its nodes are: whoever controls it reaches what those nodes reach. A superuser who
  names one accepts that.
  Existing such rows keep working and are not judged.
- A database on another Postgres server than QoD's own needs its own login. `database/create` and
  `database/update` answer `400 own_login_required` to a superuser's metastore whose `pgHost` or `pgPort`
  differ from the default's without its own `pgUser` and `pgPassword`, and QoD's login is no longer filled
  in there, whoever wrote the row. A stored password does not follow a change of host or port: send it
  again.
- QoD creates and drops no Postgres database on another server than its own. A database there needs its
  catalog database to exist first (`400 catalog_database_missing` names it), `database/delete` and a
  tenant delete leave it, logged at ERROR, and it cannot be branched (`400 branch_own_server`).
- `database/create` no longer takes over a Postgres database on QoD's server for a tenant admin: one
  holding anything answers `409 database_name_taken` and stays untouched, an empty one is reused. A
  superuser's create, `qod serve`'s provisioning and a manifest import still take over what is there.
  An update moving a row onto QoD's server meets the same rule.
- `database/delete` and a tenant delete drop a Postgres database only for a DuckLake row. Deleting a
  `memory` or `duckdb-file` database no longer drops one, and no row's delete drops the control-plane
  database.
- Only a superuser chooses where a database's data lies on the manager's disk or under the manager's
  keys. A tenant admin leaves `dataPath` out of a DuckLake database, and QoD places it, or names a remote
  path (`s3://`, `s3a://`, `r2://`, `gs://`, `az://`, `azure://`, `abfss://`) with explicit keys of their
  own in `objectStore`, complete for its scheme. Any other path, on any kind, and `metastore.dataPath` on
  a create or an update, answers `403 superuser_required` with nothing written, and an update cannot
  remove or weaken the keys of a row holding them. Existing rows are not judged and keep working. A
  superuser, `qod serve`'s provisioning, a manifest import and a branch still name any path.
- A tenant admin's named remote path answers `409 data_path_taken`, naming no one, at, under or above a
  folder the location rules deny: another database's data folder, one dropped within the last ten minutes,
  or a managed prefix within retention. A bucket's or a container's root, or a path with a `.` or `..`
  segment, a glob or an escape in it, answers `403 superuser_required`. A superuser, `qod serve`'s
  provisioning and a manifest import are not judged.
- A tenant admin's `objectStore` goes only with a remote path, as that path's own keys. A create sends it
  with a named remote path it completes, and with no path it answers `403 superuser_required`. An update
  changes it only on a database holding complete keys of its own, which stay complete, and any change to
  them needs the scheme's secret sent in the same request: an endpoint, a region or a key id alone answers
  `403 superuser_required`, so a stored secret goes only with what it was saved with. Every other database
  takes no change from a tenant admin: adding, changing or clearing
  answers `403 superuser_required`, nothing written. That covers a database QoD placed, a superuser's remote
  database, a local one, a value that was never complete, and one of managed storage or a branch of it,
  whose `objectStore` holds QoD's keys. A value left as stored is not judged, so an edit not touching it
  still works, and a secret sent counts as a change whatever it says.
- A node's `quack_azure` secret, the manager's `QOD_AZURE_CONNECTION_STRING`, exists only for a database
  with no `objectStore` and is scoped to its data path and its branches' prefix, as `qod_data_s3` is. Any
  other `az://` path no longer signs with it: a superuser reading one creates a secret of their own.
- A federated source's stored secrets go only where they were saved for. On a source holding a secret, a
  tenant admin's `POST .../federated-sources` (REST, MCP, CLI, console) with another `connection` or `config`
  answers `403 superuser_required`, nothing written: a superuser changes it, or delete the source and create
  it again with its secrets. The same values sent again are no change, however they are spelled, and
  `description` and `disabled` stay open, as does a source holding none.
- On a read-only federated source holding a secret, a tenant admin's write that would leave it writable
  answers `403 superuser_required`, nothing written, whoever made the source: a superuser changes it, or
  delete the source and create it again with its secrets. A write leaving a source read-only or making one
  read-only stays open, as do a source holding none and a new source created writable.
- A DuckLake create naming no path no longer answers `400`, for any caller: the database gets a folder of
  its own beside the default data path, under its composed name, stored on the row so that it cannot
  move. With no default data path, or one that is a bucket's root, it answers `400 invalid_contract`
  (use managed storage, or ask a superuser), and over a folder another database holds, whole segments,
  `409 data_path_taken`, naming no one.
- A metastore `pgUser` or `pgHost` holding whitespace, or a `pgHost` holding any of `? & = #`, is refused
  on every write, a manifest import included. No such value ever connected as intended. A stored row
  holding whitespace in `pgHost`, `pgPort`, `pgUser`, `dbName` or `schemaName` now counts as another
  server: it takes no login of QoD's and stops connecting.
- A database whose row holds no `pgPassword` and lies on another server gets none from the spawn scripts
  and fails to connect.

### Added

- **A superuser security audit**, in the console (Settings > Security audit) and the CLI (`qod admin
  security-audit`). It judges the deployment against the operator docs' "Secure in production"
  checklists, as the manager booted: 23 checks over network and TLS, secrets, identity, nodes and data,
  and the fleet, each `critical`, `warn`, `ok`, `na` or `error`, with its fix and a docs link. Findings
  name settings, counts and object names, never a secret's value. The CLI prints the critical and warning
  findings, `--json` gives every check, and it exits 3 on a critical finding (or on the statuses
  `--fail-on warn,error` names). Tenant admins are refused.
- **Each node spills to a folder of its own under a superuser's `temp_directory`.** A database's or
  pool's initSql that sets `temp_directory` (a fast disk, say) no longer makes every node of the
  database share that folder, where nodes could read each other's spill files and one node's cleanup
  could remove another's. Each node makes `<folder>/qod-spill.<marker>.XXXXXX` (`qod-spill.XXXXXX` on
  Kubernetes and fleet), mode 0700, and spills there; missing parents of the folder are created with
  mode 0700 and stay. The spawn scripts remove the leaf when the node stops and sweep it after a kill.
  The default spill folder is unchanged, and a tenant admin still cannot set `temp_directory`.
- **`qod serve --demo --with-starflow` runs Starflow beside the demo**, paired for SSO, REST and
  FlightSQL like a plain `qod serve --with-starflow`. Starflow keeps its state on H2 in
  `starflow-demo` under the qod data dir, deleted on exit, and the pairing's session secret is new
  each run and never stored. With `--s3-path` Starflow listens on 127.0.0.1 only, like the demo.
  Sign in as `acme-admin`, then open Starflow. Not on Windows, and not with `qod start --demo`.
- **`QOD_NODE_ALLOW_LOCAL_FILES=false` starts every node with its local file system off**
  (`quack-on-demand.nodeFiles.allowLocal`, default `true`, no change for anyone who does not set it; no
  Helm value, set it in the chart's `env`; it applies at each node's next start, and a node that does
  not show it, an older image or `qod fleet join`, a node started before the setting or a switch that
  failed at init, is unhealthy and not routed to, and the pool's `statusDetail` says so and what to
  do). The last init
  statements turn DuckDB's external access off: nothing on the node opens a local path outside DuckDB's
  own temp directory and the system's CA bundle, for anyone, superusers included, a catalog's file list,
  deletion schedule or Iceberg manifest included, and nothing turns it back on while the node runs.
  Spills keep working, and so do DuckLake, merges, maintenance, users' S3 credentials and Iceberg over
  REST on object storage. A database on a local data path is blocked: its pools start no node, and the
  boot banner and `/api/pool/list` say why. A create or an update that would make one answers
  `400 local_files_off`, for a superuser, and for anyone on the path QoD derives (a tenant admin naming
  a path reads `403 superuser_required` first), and a statement that would wake a suspended pool of one
  is refused at once, naming the setting; a manifest still imports one.
  `QOD_TENANT_FILES_ROOT` set with it refuses boot. What it costs: extensions the init SQL did not load
  stay out (`icu`, `json`, `parquet` and `httpfs` always work, `ducklake`, `postgres`, `iceberg`, `avro`
  only where the node's setup loaded them, any other through an initSql); a federated source that failed
  at a node's start needs a node restart to attach, as does one added to a running node; a private CA
  goes in the system bundle, since `ca_cert_file` at a path of its own is refused; views over local
  files (`qod serve <local file>`) read nothing. It covers local files only, nothing about what a node's
  own keys reach on object storage.
- The manager prints a `WARN:` line on stdout for each `iceberg_rest` federated source, when one is
  created or changed and at each boot: a node reads whatever files its catalog lists, local files
  included. It names the source and nothing of its connection, refuses nothing, and advises
  `QOD_NODE_ALLOW_LOCAL_FILES=false` with data on object storage.
- **The console edits an existing user's roles and groups.** The Edit user panel lists the roles granted
  to the user directly and its groups, adds and removes only what changed, and names the roles the user
  also holds through a group. It opens for users of an OIDC tenant too, without the password fields. A
  new "Direct pool grants" card under a tenant user's row grants and revokes pools for that user alone.
  `UserResponse` gains `directRoles`, the role names granted to the user itself (`roles` holds those and
  the ones through groups).
- **Column and row policies are edited in place** from the role panel, through the existing update
  endpoints: one call, so a policy no longer lapses between a delete and a re-create. What a policy covers
  stays fixed. The policy tabs show their counts.

### Fixed

- A JDBC `executeQuery` of `SUMMARIZE`, `DESC`, `TABLE`, `PIVOT` / `PIVOT_WIDER` or `UNPIVOT` /
  `PIVOT_LONGER` answers with its rows instead of `Statement did not return a result set` (Starflow's
  summary of a table hit it, for every user). These DuckDB reads were classified `Other`, so FlightSQL
  prepared them with no result schema; they are now reads, run once at prepare to learn their schema, as
  SHOW and DESCRIBE are. An operator who set `QOD_CLASSIFIER_SELECT` keeps that list: add the seven verbs
  to it.
- The boot banner's PROBLEMS and `/api/pool/list`'s `statusDetail` print no secret of a database whose data
  path is refused, in any spelling of the secret's name.
- `QOD_FLEET_NODE_PG_HOST` / `_PORT` rewrite only a database on QoD's own server, host and port alike. A
  database on another port of that host keeps its address in fleet assignments.
- `qod serve --help` no longer crashes with a `MarkupError`: the `--s3-path` help wrote the bucket as
  `s3://bucket[/prefix]`, which the help printer read as markup.
- Kubernetes: a node id past 63 characters no longer gets a `422`. A branch pool's id took 36 characters
  plus its tenant's and its parent's names, so a branch of a long tenant and database name answered
  `502 branch_create_failed`, and a pool with long names never started. On every runtime such an id now
  keeps its start and ends `-<hash>-<index>`, 63 characters in all, the hash being 16 hex characters of a
  SHA-256 of the tenant, database, pool and index. A node a local or fleet manager started under a longer
  id keeps it.
- Two pools could share a node id and per-pool Secrets: `-` between the names, with `_` read as `-`, made
  (`acme`, `acme_sales`, `eu_west`) and (`acme`, `acme_sales_eu`, `west`) read alike. On the local and fleet
  runtimes the second pool's create took the first's node with no error, and each then restarted the other
  on every reconcile pass. On Kubernetes the second failed to start, and its values stayed in the Secrets
  the first pool's pods read. Node ids and per-pool Secret names now put `--` between the names, and names
  that would break that are refused (see Breaking). For pools that already read alike, see Upgrading.
- Creating a column or row policy with a blank catalog, schema or table answers `400` naming the field,
  on REST, the CLI and MCP. A blank name matches no table, so such a policy was stored and never applied;
  `*` still matches every one. A manifest import keeps restoring any such row a backup holds.
- The console no longer offers what the server refuses: Delete, Locked and unchecking Admin are disabled
  on the caller's own account and on the last enabled superuser, and built-in roles and groups show a
  disabled Delete. A group's pool picker leaves out the pools it already holds, and its role picker lists
  roles made since the page opened.
- The Helm chart mounts `flightsql.tls.existingSecret`: the value was declared but never read, so setting it
  kept the self-signed certificate. The manager now reads the Secret, at `/etc/qod/flight-tls`, through
  `certKey` and `keyKey`.
- On the local runtime, a manager variable whose name holds a `KEY` segment (`QOD_METRICS_AZURE_KEY`) no
  longer reaches the nodes' environment, where a superuser's statement could read it with `getenv()`.

## 0.12.0

### Upgrading from 0.11.0

Back up the control-plane database: Liquibase `0056` runs at boot and adds the columns of a three-way
merge to `qodstate_branch_merge`. A proposal from before the upgrade reads `head_snapshot_at_propose`
NULL and is refused `409 proposal_stale` on merge: propose it again. Under HA, finish a rolling upgrade
before merging a branch: a replica still on 0.11.0 serves its fast-forward merge on a row a new replica
proposed.

On Kubernetes, read your maintenance policies first. No maintenance node has ever started on a real
cluster (see Fixed), so a database with maintenance enabled runs it for the first time after this
upgrade: its first runs do all the snapshot expiry, compaction and file cleanup that never ran.

On an OPA tenant, read any rule keyed on columns. A branch's change count now reads rowids only, so OPA
is asked about that statement with `columns: []`: a rule that refuses by column no longer refuses a
count. To keep counts from a user, refuse on the table.

### Breaking

- Branches: `POST /api/branch/merge` requires `proposalId` and `qod branch merge` requires
  `--proposal`: the approver names the proposal they read, and another one in its place is
  `409 proposal_replaced`. One that has merged is `409 already_merged`, naming the main snapshot and
  the tag: what a retry reads after an answer that was lost, or a second approver.
- Branches: a merge refuses `409 proposal_stale` when the branch moved since the proposal, where it
  used to take the newer head. Proposing a branch that is already proposed replaces its open
  proposal, and `409 already_proposed` is gone.
- Branches: a table with a column named `snapshot_id` no longer merges (`422 merge_unsupported`:
  rename the column), as one named `rowid` already did not.

### Added

- **Branches merge three ways.** Every table the branch modified merges cell by cell, by `rowid`
  (main's side is empty when only the branch changed it); a conflict refuses the merge unless the
  proposal names a winner (`--on-conflict main|branch`), `--key` catches rows both sides inserted,
  `--hold-writers` holds other commits on the merged tables. A merge that may have landed refuses
  propose with `409 proposal_unsettled`: merge again, which settles it. Maintenance expires no
  snapshot at or after the oldest live branch's fork (a merge reads main's changes over consecutive
  snapshots), so with no TTL, expiry above that fork stops until the branch is merged or discarded.
  New settings `QOD_BRANCH_MERGE_MAX_ATTEMPTS` (5) and `QOD_BRANCH_MERGE_UPDATE_CHUNK_ROWS` (50000000).
  The API changes are under Breaking.
- **One UPDATE per table up to 50M rows.** `QOD_BRANCH_MERGE_UPDATE_CHUNK_ROWS` defaults to 50000000, up
  from the 20000000 this work first used, since rowid ranges cost far more: at 1B rows, 100M changes per
  side and a 16GB limit, one UPDATE of 110M rows read 2GB in 4,253 reads and took 91 s of Apply, where 64
  ranges read 52GB in 116,756 reads and took 156 s. It stops at 50M since whether one UPDATE fits does not
  follow its size: at 1B rows, 8 threads and 16GB it passed at 44.0M rows (33.5 s of Apply, 9.3GiB spilled)
  and 68.8M (50.6 s, 22GiB), ran out of memory in Apply at 91.7M, passed at 110M (90.7 s, 45GiB) and ran
  out of memory at about 220M. An out-of-memory failure in Apply retries with ranges: on a real node at
  91.7M that took 299 s against 199 s straight to ranges, read back right and left nothing behind.
  So a higher value is a bet on that retry; set it to 20000000 to go back.
- **Any principal who may connect may branch.** A plain user, or a `--drop-admin` token, may create,
  list, read, diff, propose and discard branches over REST and MCP, in the tenant they belong to, when
  they may connect to one of the parent's pools (else `403 no_pool_access`; another tenant is `403
  tenant_forbidden`; `acl_denied` is gone from `branch create`). They propose and discard only their own
  branches (`403 not_owner`) and ask for a TTL from 1 up to the server's default (`400 invalid_ttl`).
  Merge stays admin only. Their replies follow filtered metadata: only the tables they hold a read grant
  on (`RO`, `RW` or `ALL`, never `DDL` alone) are named, `otherTables` counts the rest (new on
  `BranchChangesResponse`), and row numbers show only where their own count succeeded, never to a holder
  of a column or row policy. `BranchActor.isAdmin` is now decided for the tenant in hand: an admin of
  another tenant is a plain member here.
- **The demo on S3.** `qod serve --demo --s3` keeps the demo's data on a throwaway local SeaweedFS
  (downloaded on first use, checksum pinned, deleted on exit; refused at once on a platform with no
  SeaweedFS build, Windows on ARM), and `qod serve --demo --s3-path s3://bucket/prefix` on your own
  bucket, under a new `qod-demo-<id>` folder deleted on exit. A half key pair given as flags is refused.
  On your own bucket the demo listens on `127.0.0.1` only, as its logins are public. The Docker demo stays on a folder; on Docker, use the
  compose `seaweedfs` profile. On Windows, Ctrl-C stops the demo before it can delete its folder in your
  bucket: remove it by hand. A `qod stop` run from another terminal may stop a `--s3-path` demo before it
  finishes deleting that folder (it waits 10 s, where the demo's own Ctrl-C waits up to 90 s): give it
  `FORCE_AFTER=90`, or stop the demo with Ctrl-C.

### Changed

- `qod serve --demo` refuses `--endpoint`, `--region`, `--access-key-id` and `--secret-access-key`
  without `--s3-path`, which it used to ignore.

### Fixed

- An undrop (REST, MCP, `UNDROP TABLE`) stamps its commit with its own message whatever
  `QOD_STAMP_WRITES` says, and is not sent when its stamp fails: with the knob off, or after a stamp
  that failed, it used to land with no message, and an answer lost afterwards could not be settled
  from the catalog. A table restore, whose commit fence matches its message, does the same.
- A table restore that cannot tell whether its replace committed answers `502
  restore_outcome_unknown`, audited, and its commit fence stays armed: its COMMIT's answer was lost (a
  broken connection, a 5xx), or it answered and no commit of the restore is in the catalog yet (a kill
  leaves a COMMIT in flight), or the catalog cannot be read to settle it. Check the table before
  retrying: the replace may still land, and the fence keeps it from erasing a write committed
  meanwhile. A node's own error on the COMMIT asks the catalog first too, since a connection to the
  catalog lost during the metadata COMMIT can leave that commit durable: the commit found is success,
  and only a catalog showing no commit of the restore makes the node's refusal `restore_failed` or
  `409 concurrent_write` (which takes the fence off). Every clean answer is confirmed by the
  restore's own commit, whose snapshot is `newSnapshot`. A restore that outlives
  `restoreTimeoutSec` rolls back when its statement answers. An undrop whose stamp failed answers
  `undrop_failed` with `retryable: true`, its
  cause and "nothing was committed" (`UNDROP TABLE`: Flight `UNAVAILABLE`); a retry that finds no
  other node says what failed first. `qod catalog restore`, `qod catalog undrop` and `qod profile
  undrop` wait for the server's answer instead of giving up at 30 s.
- A database's or a pool's `initSql` whose last statement has no final `;`, even when the text ends
  in a `-- comment`, no longer runs into the statement after it. Both were lost, so the node came up
  without the setting and without whatever followed (DuckLake's own setup, at the database level).
  The spawn scripts now close every trusted text they add to the node's init SQL with a `;` on a
  line of its own; a tenant admin's untrusted text needs no terminator, since it is cut on its marker
  lines. The stored text is not changed.
- A `sql` federated source whose text has no final `;`, even when it ends in a `-- comment`, no
  longer runs into the first statement of the next source's block, which lost both; and a merge
  node's federation blob ending that way no longer swallows the branch attach. The manager now puts
  a `;` on a line of its own between the blocks; the stored text is not changed.
- A discard or a TTL expiry no longer runs under a propose or a merge of that branch, where it dropped
  the catalog and files under the run, whose end could then bring back a branch with nothing left, which
  counted toward `QOD_BRANCH_MAX_PER_DATABASE` and held back snapshot expiry on its parent. A discard
  answers `409 branch_busy` while one runs and a sweep skips the branch until its next pass; a run of
  another branch stops neither.
- A discard or a TTL expiry no longer records as abandoned a merge that landed on main with nothing on
  record, as when a manager dies between the COMMIT and its record. A discard answers `409
  proposal_unsettled` and a sweep skips the branch with an ERROR in the log: merging it again records it,
  which needs an admin other than its proposer, and until then it holds back snapshot expiry on its
  parent. Another proposal's commit stops neither, since a discard is its only way out. When main's
  catalog cannot be read to look, a discard answers `502 catalog_unavailable` and a sweep tries again at
  its next pass.
- A propose past the branch's TTL answers `409 branch_expired`, for every principal, leaving an open
  proposal as it is: since a sweep skips a branch a run holds, a loop of proposals could otherwise keep a
  branch past its TTL, and with it the snapshots of the whole database. A merge past the TTL stays allowed.
- Kubernetes: a label an API server refuses is no longer written. `quack-tenant`, `quack-tenant-db` and
  `quack-pool` hold a name as it is, so running pods and their selectors stay, or `qod.<name>.qod` when a
  label value cannot hold it: `__merge`, `__maint`, `__br_<id8>` and any slug with `_` at either end.
  Merge, maintenance and branch nodes could not start on a real cluster (`422`), and now every proposal
  of a modified table needs a merge node. A maintenance node's name no longer holds `_`, also a `422`:
  until now every maintenance run on Kubernetes ended `failed` with `node spawn failed`, its cause at WARN
  only. A pool ending in `_` gets Secret names the API accepts. A node id past 63 characters is still
  refused (`422`): a branch pool's takes 36 characters plus its tenant and parent names, and `branch
  create` answers `502 branch_create_failed`; a merge node's stays within 35.
- A table restore whose COMMIT writers tip past DuckLake's retry limit answers `409 concurrent_write`, as
  the commit fence's refusal does, where it answered `502 restore_failed`. An undrop refused that way
  answers `undrop_failed` with `retryable: true` and "nothing was committed" (`UNDROP TABLE`: Flight
  `UNAVAILABLE`).
- The console's Branches page. The create form checks a branch's name before sending it: its pattern
  never compiled in a browser. In a row diff, choosing `all` after a filter lists every change type
  again, where the list stayed on the filter. An action with no answer says it may still be running,
  where a merge read `Failed to fetch` as it ran on and landed and a gateway's 504 showed its HTML. A
  form, and what became of an action, now appear on screen, where a form could open below the fold and
  a click seem to do nothing. A failed read of the list keeps the list and what the action said, where
  it read as no branches. A merge answered `409 already_merged`, and the `merge` link of a stale row on
  a branch that has merged, read as a note, since the merge is done, not as an error. A created,
  dropped, recreated or altered table shows dashes, where it read `0 0 0` whatever it held, as rows
  are counted only for a table the branch modified. The Merge column says `cannot be merged` of a
  table listed under table conflicts, where it said `ok`.

### FlightSQL: limits before a credential

**Upgrade if clients you do not trust can reach the FlightSQL port.** On 0.11.0 and earlier, any
client that reaches it can halt the manager, with no credentials and no account: calls that never
finish held a thread each until the container was killed out of memory, or filled the heap until the
process stayed up and answered nothing. Until you upgrade, keep that port behind your network.

What a client can now see, most of it only when it sends no working credential:

- **A call with no credentials reaches server metadata and nothing else:** `GetSqlInfo` and
  `GetXdbcTypeInfo`, which the Arrow Flight SQL ODBC driver behind Power BI and Excel asks for before
  it presents its credentials. Any other call answers `UNAUTHENTICATED`, including static metadata
  such as `GetTableTypes`, which used to answer, and a `Handshake` with no credentials: send
  credentials on every call. `ListFlights` still answers `UNIMPLEMENTED`. Such a call has a command of
  at most about 4 KiB, may not be compressed, and at most 256 run at once
  (`PROXY_MAX_ANONYMOUS_CALLS`; past that `UNAVAILABLE`, "too many calls with no credentials; retry").
- **A connection that has not shown a working credential is held to little:** at most 8 streams open
  (`MAX_CONCURRENT_STREAMS`, raised once it shows one), 16 in all, `PROXY_MAX_HEADER_BYTES` plus
  16 KiB read (80 KiB by default), and 60 s. The first call with a working credential lifts all of
  it. A client that sends credentials on its first call sees no difference, with these exceptions:
  - A connection making only calls with no working credential is closed after 16 calls or 60 s, and
    the client reconnects on its next call.
  - A first statement over about 80 KiB pauses until its credential is checked. If the credential is
    missing or fails, the client waits up to 60 s or its own deadline and reads `UNAVAILABLE`, not
    `UNAUTHENTICATED`.
  - A proxy opening more than 8 streams on a new upstream connection, before it reads the server's
    SETTINGS, can lose that connection.
- **New connections can be refused.** At most `PROXY_MAX_UNAUTHENTICATED_CONNECTIONS` (1024)
  connections can be in that state at once, and no more than fit a tenth of the heap: 76 with TLS and
  44 without at a 2 GiB heap, 38 and 22 at 1 GiB. The next one is closed at once, before TLS, and the
  client reads a connection error (JDBC's `getConnection` throws): retry. A connection that has shown
  a credential does not count. Boot prints a line only when the variable was set above what fits.
- **The edge runs on a fixed pool,** `PROXY_FLIGHT_THREADS` (512, at least 16), where it started a
  thread per call with no limit. A call holds a thread while it streams its results, and past that
  number calls wait. While more tasks wait for a thread than the pool has threads, or than fit a
  twentieth of the heap, a new connection is closed at once as above, with or without a credential.
  Raise it if you run more calls than that at once.
- **A DoPut waits within limits:** at most a quarter of `PROXY_FLIGHT_THREADS` wait for their data at
  once (past that `UNAVAILABLE`, "too many concurrent updates; retry"), each for 30 s (`TIMED_OUT`),
  for at most 16 MiB of data (`INVALID_ARGUMENT`, "bound parameters are not supported"). JDBC and ADBC
  half-close at once and are unaffected. Arrow Java's literal `FlightSqlClient.executeUpdate` reads
  its answer before it half-closes, so it gets `TIMED_OUT` after 30 s, where it used to wait for good.
- **A password that could not be checked no longer reads as a failed login.** When the database behind
  password logins is down, or clients retrying a wrong password keep its connections busy, a correct
  login waits up to 5 s and is told to retry: `UNAVAILABLE`, "the password could not be checked right
  now; retry" on FlightSQL, the same text on the native front door, and `503 auth_unavailable` on
  REST. It used to read as a failed login (`UNAUTHENTICATED`, "Database error"; REST
  `401 invalid_credentials`). A wrong password still gets its usual answer when the check can run.

Known limits. A flood of wrong passwords, or of bearer tokens naming a tenant whose identity provider
hangs, holds the edge's threads, so FlightSQL calls wait and new connections are refused for every
tenant while it lasts. Clients retrying a wrong password can also keep a correct login from being
checked: retry, and look for the client sending the wrong password. A few silent connections a second
keep new connections out; connections that have shown a credential go on working, though a flood can slow them. A client
with a valid login is not held to any of these limits and can still fill the heap. Behind an HTTP/2
proxy the connection limits apply per upstream connection. None of these refusals is logged or counted.
Keep the port behind your network where that matters. On a network you do not trust, put a gRPC-aware
proxy with stream and per-address connection limits in front of it.

### FlightSQL: metadata over ADBC

ADBC's `adbc_get_objects` and `adbc_get_table_schema` work: a metadata call's stream now carries the
schema its `FlightInfo` announces, and ADBC refused the difference with "inconsistent schema".

## 0.11.0

### Upgrading from 0.10.x (read first)

0.11.0 moves every authorization decision into the node. It is not a drop-in upgrade: a manager
still carrying some removed settings refuses to boot, every node must restart, and tenant users lose
access the old switches used to grant. Work through these steps in order; the sections below give
the details.

Before upgrading:

1. Back up the control-plane database. Liquibase `0047` to `0055` run at boot, and `0055` drops
   the `qodstate_pool.lockdown` column the previous release reads.
2. Replace the static API key: mint PATs for automation (`qod login`, then `qod auth pat create`),
   point MCP clients and SCIM connectors at them, then remove `QOD_API_KEY` from every
   environment, chart value and Compose file. A manager with it set ignores it and warns at boot, so
   whatever still sends it stops working.
3. Unset `QOD_ACL_ENABLED`, `QOD_ACL_FILTERED_METADATA`, `QOD_ACL_DIALECT` and `QOD_NODE_LOCKDOWN`
   everywhere (`qod setup --unset <NAME>` for a persisted one), with their HOCON keys
   (`quack-flightsql.acl.*`, `quack-flightsql.nodeLockdown`): boot refuses
   `QOD_ACL_FILTERED_METADATA` and `QOD_ACL_DIALECT` at any value, and the other two when set to
   off (any other value only warns), in either form. Drop the Helm values `security.aclEnabled`
   and `security.nodeLockdown` too: the chart no longer reads them, so they change nothing, but the
   same variables set through the chart's `env` are refused at boot like any other.
4. Grant tenant users what they read: enforcement can no longer be turned off, and per-pool
   lockdown is gone.
5. On OPA tenants, update the policies for the node's input (`columns`, `via`, `locations`).
6. If users load files, set `QOD_TENANT_FILES_ROOT`, and list in `QOD_USER_S3_ALLOWED_ENDPOINTS`
   any endpoint other than AWS that users' own S3 keys target.
7. In fleet mode set `QOD_INTERNAL_URL` on every manager, on the node verdict listener's port (the
   REST port + 1 by default, `QOD_INTERNAL_PORT`), and let the servers reach that port, and only
   them: a client that reaches it can hold its connection slots, which stops authorization (see
   "Limits on unauthenticated work"). Name this host's own address in the URL, as a literal, and the
   listener binds only that address; with another host name it binds where REST binds. Boot refuses
   a URL naming the REST port. On Kubernetes, with or without the chart, nodes call port 20901: set
   `networkPolicy.enabled=true`, or any pod can hold its slots, and open it to node pods alone in any
   policy of your own. Without the chart also set `QOD_POD_IP`. Under HA, set `QOD_NODE_KEY_SECRET`
   to the same value on every replica, or leave it unset on all.
8. On every runtime the REST port + 1 (20901 by default) must be free, or set `QOD_INTERNAL_PORT`:
   the node verdict listener binds it, and two managers on one host on consecutive REST ports are
   the likeliest clash. `run-jar.sh` and `run-jar.ps1` check it before they start.
9. Run the manager on JDK 21 or later (`java -jar`, `run-jar.sh`; the image has it). An older JDK
   boots with a warning.
10. The REST port now refuses a request line or a header block over 8 KiB (`431
    headers_too_large`), which a browser with many cookies on the manager's host can reach,
    including on `localhost`, where every port shares them: `QOD_REST_MAX_HEADER_BYTES` raises it.
11. A proxy in front that re-sends a POST as chunked gets `411` on login and the other public
    routes: it must send a `Content-Length`.
12. A `JAVA_OPTS` in a container's environment or the chart's `env` now takes effect (the image
    ignored it), and `docker-compose.yml` and `scripts/docker/run-docker.sh` pass on the
    `JAVA_OPTS` of the shell that runs them: check yours.
13. With the chart the heap becomes 2 GiB and direct memory 512 MiB (`javaOpts`; both were 1 GiB).
    With a memory limit under 3Gi set `javaOpts` first, or the kernel kills the pod. Review any
    `env.JAVA_OPTS`: it takes effect now, and replaces `javaOpts`.
14. `helm upgrade` fails on `env.QOD_INTERNAL_URL` (at any replica count), `env.QOD_INTERNAL_PORT`
    and `env.QOD_POD_IP`: the chart sets the pod's address and the listener's port itself, so unset
    them.
15. Read "Limits on unauthenticated work" below for the rest: the `/metrics` scrape shared for 4 s,
    the audit rows that changed (alert rules that count them), the identity provider and OPA
    exchange limits (and `net.ipv4.tcp_tw_reuse` on Linux), each HTTPS OPA call now a TLS
    handshake, and the 300 s a front door message has to arrive in.

During the upgrade:

16. Upgrade every HA replica together: scale to one replica or use a `Recreate` rollout, since
    `0055` drops a column the previous release reads.
17. Upgrade the `qod` CLI with the manager, and in fleet mode upgrade `qod` on every server.

After upgrading:

18. Restart every node. Nodes speak protocol 6 with session handle v4; a node started by an earlier
    release, or an earlier node image, does not work with this manager. On Kubernetes pull this
    release's node image.
19. Read the boot log. Review the WARNs about untrusted initSql and `sql` federation sources (a
    superuser re-saves what should stay trusted), and the ERROR lines naming tenants whose
    sign-in `clientSecretRef` was parked (a superuser restores each one). A line `... takes at most
    N of the M connections of QOD_..._MAX_CONNECTIONS` says a listener fits fewer connections than
    configured: raise the heap, for example `JAVA_OPTS=-Xmx2g`. A `WARNING: this JDK has no
    HttpClient.shutdownNow` says to run on JDK 21 or later.
20. If tenant admins are not fully trusted, rotate the manager's secrets as described under
    "Security: upgrade promptly" below.
21. Tell tenant users that DuckDB's built-in listing views are now refused to them
    (`pg_catalog.*`, `sqlite_master`, bare `SHOW` / `DESCRIBE`, `system.information_schema.*`).
    They keep `information_schema.*`, `SHOW TABLES` and `duckdb_*()`, filtered to their grants.

### Limits on unauthenticated work

A client with no credentials can no longer halt the manager through the REST port, the Quack front
door, the node verdict listener or FlightSQL's direct memory, and one that reaches only the REST
port can no longer stop authorization. A flood of connections can still fill the REST port's and
the front door's slots, which in fleet mode also stops the servers' heartbeats (their nodes are
unroutable after 30 s): limit connections in a proxy or firewall in front. FlightSQL still admits
calls with no credentials and still reads DoPut streams, and password checks are unchanged.

- **Node verdicts have their own listener**, on the REST port + 1 (`QOD_INTERNAL_PORT`, the chart's
  20901): slow clients on the REST port cannot stop authorization. `POST
  /api/internal/authz/*` is served only on this listener. With `QOD_INTERNAL_URL` unset the decide
  URL names the pod IP, else loopback, whatever `QOD_ON_DEMAND_HOST` says. The listener binds
  loopback for a loopback URL, the URL's own address when that is a literal address of this host,
  else the REST bind address. It serves at most 256 connections at once
  (`QOD_INTERNAL_MAX_CONNECTIONS`), and reads a call's body, up to 1 MiB within 5 s, before it can
  check the call's signature, so a client that reaches it can hold a slot and about 1.4 MiB of heap
  in each. Keep clients off this port: one that reaches it can fill those slots, which stops
  authorization. The chart refuses `env.QOD_INTERNAL_URL` at any replica count: its Service has no
  verdict port.
- **Request bodies are limited** on the REST port and the Quack front door. REST: 64 KiB on public
  routes (`QOD_REST_MAX_PUBLIC_BODY_BYTES`), 1 MiB on a module's public routes
  (`QOD_REST_MAX_MODULE_PUBLIC_BODY_BYTES`, counted in the connection budget on a manager that has
  such routes), 16 MiB elsewhere (`QOD_REST_MAX_BODY_BYTES`), 30 s to arrive
  (`QOD_REST_BODY_TIMEOUT_SEC`), answered `413 payload_too_large` and `408 request_timeout`.
  Quack front door: 64 KiB for a CONNECTION_REQUEST (`QOD_QUACK_MAX_CONNECT_BODY_BYTES`) within 30 s
  (`QOD_QUACK_CONNECT_BODY_TIMEOUT_SEC`), a live session's message within 300 s
  (`QOD_QUACK_BODY_TIMEOUT_SEC`; boot refuses a connect timeout above it, or either above 86400), and
  nothing read for a message that names no live session; a body that misses its deadline is answered
  `408`. With TLS on, its reads have a 60 s deadline. It also refuses a token of more than 32
  `key=value` pairs. `QOD_REST_MAX_CONNECTIONS` and `QOD_QUACK_MAX_CONNECTIONS` set the connection
  limits.
- **Request lines and headers are limited, and each of these listeners takes no more connections than
  fit its share of the heap.** REST: 8 KiB each (`QOD_REST_MAX_HEADER_BYTES`), the front door 4 KiB
  (`QOD_QUACK_MAX_HEADER_BYTES`), the verdict listener 4 KiB, answered `431`. The HTTP server's own
  limit is 40 KiB each, which let one client with no credentials halt the manager. A browser with many
  cookies on the manager's host or parent domain can reach 8 KiB and then sees `headers_too_large`:
  raise the variable, and fewer connections fit. `QOD_REST_MAX_CONNECTIONS`,
  `QOD_QUACK_MAX_CONNECTIONS` and `QOD_INTERNAL_MAX_CONNECTIONS` are ceilings (1024 by default for
  REST and the front door): a listener takes fewer when a fifth of the heap cannot hold them (at a
  1 GiB heap 260, 431 (322 with TLS) and 145), and boot prints a line saying so. Raise the heap
  (for example `JAVA_OPTS=-Xmx2g`) to take more.
- **FlightSQL:** messages over 16 MiB (`PROXY_MAX_INBOUND_MESSAGE_BYTES`) and header lists over 64 KiB
  (`PROXY_MAX_HEADER_BYTES`) are refused, with or without credentials (a message is answered
  `RESOURCE_EXHAUSTED`). Netty counts its direct memory apart from the JDK's, so a flood of FlightSQL
  calls fails its own streams and leaves the other listeners' reads alone. Direct memory can now
  reach twice `-XX:MaxDirectMemorySize`, Netty's and the JDK's each (`-Dio.netty.maxDirectMemory`
  sets Netty's alone). A launch with `-cp` must pass `--add-opens=java.base/java.nio=ALL-UNNAMED`,
  and boot warns otherwise.
- **`GET /metrics` shares one scrape for 4 s**, writes it in chunks of at most 8 KiB, and gives a
  response 30 s to finish. It used to build a copy of the scrape for every request and hold it until
  the client read it, at the cost of a refresh and a serialization each. A request that waits 10 s for
  a scrape in progress answers `503`, and a scraper that polls more often than every 4 s sees repeated
  samples.
- **Anonymous auth routes write and call less.** `GET /api/auth/oidc/logout` writes an audit row and
  calls Starlake only for a live session: it wrote a row and started a detached call for any cookie,
  whatever it held. A login refused with `sso_required` (per tenant) and a denied `POST
  /api/auth/sso/redeem` write at most one audit row a minute each per replica, where each wrote one
  per request, kept for the audit retention. Audit rows written for REST calls drop control
  characters (a tab or a line break reads as a space) and cap a name at 256 characters and a
  detail value at 1024.
- **Exchanges with a tenant's identity provider and OPA are bounded.** A tenant admin picks the
  issuer, and anyone can make the manager call it, so an issuer a tenant admin set could halt the
  manager for every tenant. A discovery document or token answer is read under 256 KiB and 15 s
  over the whole exchange, a JWKS under 50 KiB and 5 s and never from `file:`, and a token nested
  too deeply is refused. A discovery document is refused (the sign-in then fails with
  `discovery_failed`) when its `jwks_uri`, `token_endpoint` or `authorization_endpoint` is not an
  absolute http(s) URL, or when one of its fields, or the issuer URL, is over 2048 characters. A
  failed discovery is remembered for 10 s and a good one for a day. At most 128 such exchanges run
  at once, half of them to any one origin; OPA has its own 256, split the same way, and a decision
  past that answers a retryable `UNAVAILABLE`. These clients speak HTTP/1.1 only, as the JDK's
  HTTP/2 reader queues frames with no bound; the
  manager-wide password grant and the Google group lookup, which an operator configures, only keep
  to HTTP/1.1, and read a whole answer. Each exchange uses a client and a connection of its own,
  closed when it ends, so on Linux sustained exchanges to one identity provider or OPA instance
  above about 470 a second run out of local ports unless `net.ipv4.tcp_tw_reuse=1`. A JWKS URL may
  now redirect from http to https. Errors quote no status line or body of what a server answered,
  only its status code. Run on JDK 21 or later: boot prints a warning on an older one, where the
  connection of a refused answer can stay open.
- **Chunked framing is refused before a credential:** `411` (`length_required` on REST) on public REST
  routes, the front door and the node routes. A client sending a body with a `Content-Length` is
  unaffected, and an admitted REST or MCP caller may still send chunked.
- **A nested JSON body no longer halts the manager.** One anonymous POST of 8 KB holding `[[[...]]]`
  ended the JVM. REST, MCP and the node routes refuse JSON nested past 256 levels (REST:
  `400 json_too_deep`).
- **`GET /ready` and `POST /api/auth/sso/redeem` no longer block a compute thread.** `/ready` runs one
  database ping at a time, and other callers get the last answer.
- **Image and chart:** the image's ENTRYPOINT expands `JAVA_OPTS`, and the image exposes 20901. The
  chart passes `javaOpts`, default `-XX:MaxRAMPercentage=50 -XX:MaxDirectMemorySize=512m`, so its heap
  goes from 1 GiB to 2 GiB and its direct memory from 1 GiB to 512 MiB under its default 4 GiB
  limit. Below a limit of 3Gi set your own. A stale `env.JAVA_OPTS`, ignored before, now takes effect
  and replaces `javaOpts`.

### Phases A-C

- **Security: upgrade promptly, and rotate the manager's secrets if tenant admins are not fully
  trusted.** A manager where tenant admins are not fully trusted, and where tenants could set their
  own sign-in configuration, should upgrade to this release promptly and then rotate every secret
  held in the manager's environment, in particular `QOD_SESSION_JWT_SECRET` (which also ends every
  open session), `QOD_PG_PASSWORD` and the cloud credentials. `QOD_API_KEY` is not rotated but
  unset: this release removes the static API key, and a manager with it set ignores it and warns at
  boot (see below). Also review the personal access tokens owned by superuser rows and the recent superuser
  sign-ins in the audit log.

- **Security: BREAKING: a tenant's sign-in stays inside that tenant.** Management sign-in and the
  tenant sign-in settings now hold these rules:
  - A tenant SSO login takes its grants from that tenant's `qodstate_user` rows only, the email
    fallback included: an identity whose rows are all in other tenants, or whose only row is a
    superuser's, is refused `403 not_provisioned` (the browser lands on
    `/ui/?error=not_provisioned`), and superusers sign in through the bare `/ui/` login or a
    password login without a tenant. Before, the lookup matched the identity against every
    realm's rows.
  - A tenant that signs in with passwords takes no SSO: `/api/auth/oidc/start` answers `400
    oidc_not_configured` and the callback lands on `/ui/?error=oidc_not_configured` for a tenant
    whose provider is `db`, whatever sign-in keys its auth config still holds: the provider
    decides, not the leftover keys. An OIDC tenant whose sign-in is incomplete (no issuer, client
    id or client secret), and an unknown tenant, take no SSO either.
  - BREAKING: the same rule now covers a password login answered by the manager-wide Keycloak or
    Azure password grant (`QOD_AUTH_KEYCLOAK_ENABLED`, `QOD_AUTH_AZURE_ENABLED`). The basic chain
    tries it after the database authenticator, so with one enabled a tenant's password form also
    accepts that IdP's passwords. Such a login took its rights from the IdP's role claim, so an
    `admin` claim opened a superuser session through any `db` tenant's login form, or without a
    tenant under `identitySource=db`, with no `qodstate_user` row at all. It now signs in as the
    QoD user with the same user name as the IdP account, matched by the token's `preferred_username`
    (see the next bullet for a token without one) and never retried with the email claim, and gets
    that row's rights only: for a tenant login a row of that tenant (an admin row opens the
    console, a `user` row the Profile page), for a login without a tenant the rows the user name
    holds in any realm (a superuser row, or admin rows of one or more tenants). No row answers
    `403 not_provisioned`, and an IdP role claim no longer makes anyone admin or superuser. Since
    the user name picks the row, the IdP's user names must be assigned by an administrator, not
    chosen by the account holder: an IdP realm that lets people choose their own user name lets
    them sign in as any QoD user of that name, the seeded superusers `admin@localhost.local` and
    `admin` included. This holds on the data plane too: a FlightSQL or native Quack front door
    handshake binds the row its token's `preferred_username` names, a superuser row on a
    `superuser=true` handshake (a Keycloak realm with "email as username" and self-registration
    lets a registrant choose `admin@localhost.local`). Operators who relied on IdP `admin` claims create the rows first (`qod user
    create`). Logins verified by the database authenticator are unchanged.
  - BREAKING: an identity-provider login counts an email address only when the IdP marks it
    verified (`email_verified` true), because an address the account holder typed could otherwise
    name another user's row, the superuser's included. The IdP authenticators (the OIDC and
    external JWT bearers, the password grant) name the user by the token's `preferred_username`,
    else its email claim, else its subject. A user name that came from the email claim (a token
    without `preferred_username`) binds a row only when that address is verified, else the login
    is refused `403 not_provisioned`; single sign-on also falls back to the email claim, when the
    user name matches no row, only when it is verified. A provider that does not emit
    `email_verified` no longer matches rows by email: have its tokens carry `preferred_username`
    and name the rows by it, or have them carry `email_verified`. The rule holds on every plane: a FlightSQL or native Quack front door
    handshake whose user name came from an unverified email claim (the manager-wide password
    grant answering a basic handshake, a manager-wide bearer, a tenant's own bearer) is refused
    as unauthenticated, with a message naming the cause, and binds no row. Before, such a name
    bound any row it matched, the seeded superuser `admin@localhost.local` included on a
    superuser handshake. A token that names no user (no `preferred_username`, email or sub) is
    refused everywhere too: a password-grant token is never named by the text typed into the
    form, and a bearer token is no longer named `unknown`; on the data plane a blank user name
    is refused rather than replaced by the token's subject.
  - BREAKING: a token that carries an `email` claim but no `preferred_username`, and whose
    `email_verified` is not true, is now refused on the management and the data plane alike (a
    token with neither claim is named by its subject, as before, and is unaffected). Remedy: have
    the tokens carry `preferred_username`, or `email_verified: true`. The two setups most likely
    to hit it:
    - an operator-run external JWT signer (`JWT_SECRET_KEY` / `JWT_PUBLIC_KEY_PATH`, data plane
      only, so its naming changes for the first time in this release) whose tokens name users by
      `email`: add `preferred_username`, or `email_verified: true`, to the tokens it mints;
    - Azure AD (Entra ID), which never sends `email_verified`: a v1 access token carries no
      `preferred_username`, so one named by its `email` claim is always refused. Issue v2 tokens
      (`accessTokenAcceptedVersion: 2` in the app registration's manifest), which carry
      `preferred_username`.
  - A REST or MCP statement binds a superuser row only when its caller is a superuser (a
    superuser session, or a PAT owned by a superuser); any other caller binds a row of its own
    tenant, as the FlightSQL handshake already ruled.
  - A tenant's OIDC client secret is a write-only stored value that its own admins may set:
    `tenant/setAuth` field `clientSecret`, MCP `set_tenant_auth` argument `client_secret`, `qod
    tenant set-auth --client-secret-prompt` or `--client-secret-stdin` (`--clear-client-secret`
    removes it), and the admin UI's Auth Provider page. No response carries it
    (`clientSecretSet` says whether one is stored), a manifest exports it as `***REDACTED***`,
    and it is bound to the issuer it was saved with: a save that changes `issuerUrl` without a
    new secret removes it, as the tenant OPA token never follows an OPA URL change. The admin UI
    warns before a save that would remove it, or that would leave the tenant's OIDC sign-in
    incomplete (an issuer URL, a client ID and a secret are all needed).
  - A `clientSecretRef` (`env:NAME`) reads the manager's own environment, so only a superuser may
    add or change one: anyone else gets `403 superuser_required` and nothing is written. Under a
    new issuer a carried reference survives only in a superuser's write, which may pair a
    reference with the new issuer; a tenant admin's carried reference is dropped. A tenant has one
    secret source (`400 secret_conflict` for a value and a new reference in one write); a value
    made only of whitespace is refused (`400 invalid_client_secret`), and so is a `clientSecret`
    key inside `authConfig` (`400 invalid_auth_config`).
  - BREAKING: a password login naming a tenant whose console sign-in is OIDC (`POST
    /api/auth/login` with that `tenant`, `qod login --tenant`) answers `400 sso_required`: open
    `/ui/?tenant=<tenant id>`, or use a personal access token. No password is checked and no
    lockout counter moves. SQL clients keep their passwords: FlightSQL and the native front door
    are unchanged. Tenant SSO now works under either `identitySource`: the admin-console SSO
    service is wired whatever `QOD_MGMT_IDENTITY_SOURCE` says, which now picks only the bare
    `/ui/` login mode (under `db` it stays a password form, even with `QOD_MGMT_OIDC_*` set).
    Before, `/api/auth/oidc/start` answered `404 auth_mode_disabled` unless it was `oidc`, so
    under the default `db` such a tenant's admins signed in with passwords; they now sign in
    through the tenant's identity provider. Upgrade step: a manager running `identitySource=db`
    that serves tenant SSO must set `QOD_MGMT_PUBLIC_BASE_URL` and register
    `${QOD_MGMT_PUBLIC_BASE_URL}/api/auth/oidc/callback` as a redirect URI on each tenant's IdP
    client. Left unset, the redirect URI the manager sends is
    `http://localhost:<manager port>/api/auth/oidc/callback`, and the boot warning about it only
    appears under `identitySource=oidc`, at WARN, below the default ERROR level.
  - BREAKING: secret references saved before this release are parked, since who saved them was
    not recorded. Liquibase `0048` adds the `qodstate_tenant.auth_client_secret` column and moves
    each tenant's `clientSecretRef` to `clientSecretRefUnconfirmed`, which nothing reads. After
    the upgrade every tenant whose sign-in used a reference is misconfigured until a superuser
    restores it: its console sign-in answers `tenant_oidc_misconfigured` and its password login
    is refused too, so only a superuser, through the bare `/ui/` login, can open its console. A
    superuser restores it by saving the reference again (`qod tenant set-auth <tenant>
    --auth-provider <provider> --auth-config issuerUrl=... --auth-config clientId=...
    --auth-config clientSecretRef=<reference>`; the save replaces the whole auth config); the
    tenant's admins can store the secret themselves instead, but only with a personal access
    token or a session they already hold. Every boot logs an error line per parked tenant naming
    the reference and that command (a parked value that is not a secret reference is not
    printed, and its line asks for a secret source instead), and asking the superuser to confirm
    that the tenant's `issuerUrl` is its own identity provider. A save that carries a secret
    value or a reference drops the parked key, through any client (REST, MCP, the CLI or the
    admin UI), which ends the error line; so does a save that changes `issuerUrl` or leaves the
    key out, but the sign-in then stays unconfigured until a secret source is set. A manifest
    exported before this release still carries active `clientSecretRef` values, and importing it
    re-activates them without this review: check those references first. In an HA rolling
    upgrade, finish the rollout before tenant admins edit sign-in settings: a 0.10.1 replica
    still serving writes accepts a reference from a tenant admin without the superuser rule, and
    what it writes after the migration ran is not parked, so otherwise review the tenants'
    references afterwards (`qod --json tenant list`).
  - Manifests: a tenant's `clientSecret` is exported as `***REDACTED***` and imports as the
    tenant OPA token does: the marker keeps the stored value only while `issuerUrl` is unchanged
    and is refused otherwise, a whitespace-only value is refused (an empty string means no
    secret), and so is a tenant that carries a secret and a `clientSecretRef`, or a
    `clientSecret` key inside `authConfig`. BREAKING: a tenant with no `clientSecret` in the
    manifest ends up with none, so a hand-written manifest that leaves it out removes a stored
    secret.
  - BREAKING: the per-tenant FlightSQL bearer override no longer reads a `clientSecretRef`, which
    bearer validation never used: a Google, Keycloak or Azure AD tenant that set its other
    per-tenant fields without one now validates bearer tokens against its own client instead of
    the manager-wide one, so its tokens must carry that client id as audience (existing tenants
    in that state change behavior as soon as this release runs). Its own admins can turn this on,
    since the override needs no superuser-only reference.

- **BREAKING: the static API key is gone.** The manager no longer accepts `QOD_API_KEY` /
  `quack-on-demand.apiKey`: every REST, MCP and SCIM caller is a session or a personal access
  token (PAT), and every admin action is attributed to a user. A non-empty `QOD_API_KEY` in the
  environment, or a non-empty `quack-on-demand.apiKey` in an operator's config file, is ignored,
  with "WARNING: QOD_API_KEY (quack-on-demand.apiKey) was removed and is ignored: the manager no
  longer accepts a static API key, so clients sending it are refused. Use a personal access token
  (qod auth pat create) or a qod login session, and unset QOD_API_KEY." on stderr at boot; an
  empty value passes silently (older Compose files render `API_KEY=` as one). Boot
  no longer generates a key, prints no secret (see the session secret entry below), and it
  refuses to start when nothing could create a session: no password backend
  (`QOD_AUTH_DB_ENABLED=false` and no Keycloak or Azure one) and no system-scope OIDC sign-in
  (`QOD_MGMT_IDENTITY_SOURCE=oidc` with `QOD_MGMT_OIDC_ISSUER_URL` and `QOD_MGMT_OIDC_CLIENT_ID`
  set). These refusals read the configuration alone and come first, before the manager binds a
  listener, migrates its database or seeds an admin (on the embedded control plane its Postgres
  is already up, and is stopped again). The
  admin UI's no-login mode is gone too: with no auth provider the UI used to skip the login
  screen and run as a synthetic `anonymous` superuser; such a manager now refuses to boot, so
  the UI always shows a login. What replaces each use of the key:
  - an operator's CLI or curl: a `qod login` session, or a PAT in `QOD_TOKEN`, sent as
    `X-API-Key` (the header keeps its name); a 401 from the CLI says "run qod login, or set
    QOD_TOKEN to a personal access token". `GET /api/auth/whoami` (`qod whoami`) now accepts a
    live PAT too and answers with its owner's identity and the token's own scope, where it used
    to answer `401 invalid`;
  - CI and IaC: a PAT an admin mints once (`qod auth pat create`), or `qod login
    --password-stdin` inside the job (the password on the first line of stdin, never in a flag or
    an env var);
  - MCP clients: a PAT as `Authorization: Bearer`, the only credential `/mcp` admits (a superuser
    PAT still passes `tenant` explicitly);
  - SCIM connectors: a tenant-admin PAT as `Authorization: Bearer`, pinned to its tenant;
  - Starflow's pool listing: the user's own session against `GET /api/profile/pools` (below);
  - recovery: `qod admin reset-password`, which now re-enables a disabled superuser when
    `--username` names it (its personal access tokens then work again; a reset of the configured
    admin names without `--username` leaves a disabled account disabled and says so); a deleted
    superuser row comes back at the next boot with `QOD_ADMIN_PASSWORD` set.

- **Sessions survive a restart without `QOD_SESSION_JWT_SECRET`, and HA no longer needs it.** A
  manager with no session secret configured used to mint a random one per boot and print it in a
  `GENERATED BOOT SECRET` banner, so every UI and CLI session (and every password-reset link) died
  with the process, and HA refused to boot. The first boot now generates the secret once and
  stores it in the control-plane database (new table `qodstate_boot_secret`, Liquibase `0049`, row
  `session_jwt`); every later boot and every HA replica reads the same row (replicas booting
  together converge on one value). The banner is gone: boot prints one line naming the source,
  `session secret: from QOD_SESSION_JWT_SECRET (quack-on-demand.auth.management.sessionJwtSecret)`,
  `session secret: generated and stored in the control plane` or `session secret: stored in the
  control plane`, never the value. A non-empty
  `QOD_SESSION_JWT_SECRET` still wins and is never written to the database (the stored row is left
  as it is, so unsetting the variable falls back to it); `qod start --with-starflow` and Compose's
  Starflow profile keep pinning one, since Starflow verifies the manager's tokens with it. HA no
  longer refuses an empty secret, and the Helm chart's `sessionJwtSecret` /
  `existingSessionJwtSecret` are optional at any `replicaCount` (when set, the chart now passes
  them with one replica too, where it used to ignore them). Rotate the stored secret with
  `DELETE FROM qodstate_boot_secret WHERE name = 'session_jwt'` and a restart of every replica:
  every session and outstanding reset link ends. Trust boundary: a writer of the control-plane
  database (its admin, or anyone holding the control-plane login, nodes that inherit it included)
  gains nothing new, since it can already rewrite `qodstate_user`. A read-only holder (a `pg_dump`
  backup, a snapshot, a read replica, a SELECT-only role) now also gets the management plane: on an
  install with no `QOD_SESSION_JWT_SECRET` it can forge a superuser session. That comes on top of
  the credentials the same database already stores, among them tenant catalog `pgPassword` and
  duckdb-file encryption keys, object-store keys, inline federation secrets, the node-key secret,
  the manager's bearer to each node, tenant OIDC client secrets and tenant OPA tokens. Protect control-plane backups and replicas like the secret itself;
  when they are less trusted than the manager, pin `QOD_SESSION_JWT_SECRET` from an external secret
  store: nothing is persisted then, and backups never carry it.

- **REST and MCP data statements run as their caller.** Preview, data diff, undrop, restore,
  Iceberg views, branch counts requested over REST and MCP `run_sql` go through the FlightSQL
  handshake's gate (tenant and pool kill switches, user registered and enabled, pool access) and
  run in-engine as that user's principal, never as `System`, which stays for the manager's own
  work. A superuser known only through OIDC, with no `qodstate_user` row, is refused there, as on
  FlightSQL. The self-lock and self-delete guards now apply to every caller, the audit and the
  telemetry no longer record a `static-key` actor, and `qod fleet approve` records the approving
  user in `approved_by`.

- **BREAKING for the CLI and its launchers.** `api_key` and its `QOD_API_KEY` env name leave the
  CLI settings; `token` (`QOD_TOKEN`, a session or a PAT) is its only credential, and `qod status`
  lists pools with it. `qod setup` loses its key prompt and `--api-key`. `qod start` and
  `qod serve` (with or without `--demo`) refuse to launch while `QOD_API_KEY` is set in the shell
  or stored in the profile's `[start]` table, naming where it is and how to remove it
  (`unset QOD_API_KEY`, or delete the line from the `[start]` table of the named profile file).
  `qod serve` no longer hands its manager a per-boot key: it writes a spec file and the manager
  provisions the tenant, database and pool itself (`QOD_SERVE_PROVISION`, an add-only boot hook
  that never updates or deletes, reporting to `serve-provision.outcome.json`), so later boots
  need no credential to provision. A later boot waits for a routable node with `QOD_TOKEN` or
  the profile's unexpired session when that credential can list pools, and prints the
  node-warming note only when none can. The spec file is deleted once the manager reported, and
  in any case when the manager exits (Ctrl-C, a refused boot, a release that never reads it).
  An existing database whose kind, data path or init SQL differ, or a pool name already serving
  another database, is refused with the way out (`qod serve <target> --name <other>` or
  `--pool <other>`), on its own line in attach mode, never as a `finish by hand:` command; the
  manager's reason names the existing row's kind and data path, not the ones the serve asked
  for. Any other refused step is printed with its `finish by hand:` command. A launcher/manager
  version mismatch now says to run the manager release matching this CLI (`qod --version`
  shows it). `qod setup --no-auth` (or `QOD_AUTH_DB_ENABLED=false`) warns that the manager
  then refuses to boot without another authenticator. Attach mode (a manager already running) provisions with
  `QOD_TOKEN`, the profile's session or a password prompt, and otherwise refuses with "run qod
  login, set QOD_TOKEN, or run qod serve in a terminal". `--with-starflow` now shares only the
  session secret with Starflow.

- **BREAKING for Helm, Compose and Docker.** The chart drops `apiKey.*`, its `<fullname>-apikey`
  Secret and the `QOD_API_KEY` env it rendered; it fails on an `apiKey` value with "apiKey was
  removed: the manager no longer accepts a static API key; use a personal access token" (an
  all-empty block left from an older values file passes) and requires `admin.password` or
  `admin.existingSecret`, since nobody could log in without an admin. `docker-compose.yml`
  passes no `API_KEY` to the manager or to Starflow, `starflow-db-init` needs only
  `SESSION_JWT_SECRET`, and `scripts/docker/run-docker-compose.sh` and `run-docker.sh` stop
  generating and forwarding it (each warns about a leftover `API_KEY`). `run-docker.sh` now
  refuses `AUTH=false` up front, since it can pass no other FlightSQL authenticator; under
  Compose, `AUTH=false` boots only with another FlightSQL authenticator and a way to sign in to
  the admin UI (see the next entry and `.env.example`). The kind rig and `test-api.sh` log in as
  the seeded admin.

- **BREAKING: the trust-the-client FlightSQL and Quack mode is gone.** With no
  `quack-flightsql.auth` provider at all (`QOD_AUTH_DB_ENABLED=false` and no Keycloak, Azure,
  Google, AWS or external JWT provider), the FlightSQL edge and the Quack front door trusted the
  client: they bound whatever user it named, superusers included, with no password, and the edge
  logged `auth: OPEN (trust-the-client ...)`. The manager now refuses to boot in that state, with
  "the FlightSQL edge and the Quack front door have no authenticator: ...", naming what to set:
  `QOD_AUTH_DB_ENABLED=true`, a Keycloak or Azure password backend (`QOD_AUTH_KEYCLOAK_ENABLED`,
  `QOD_AUTH_AZURE_ENABLED`), or a bearer provider (`JWT_SECRET_KEY` or `JWT_PUBLIC_KEY_PATH`,
  `QOD_AUTH_GOOGLE_ENABLED`, `QOD_AUTH_AWS_ENABLED`). System-scope OIDC (`QOD_MGMT_OIDC_*`)
  signs in to the admin UI and REST only and adds no FlightSQL provider, so `AUTH=false` with
  system-scope OIDC alone is refused too. The handshake itself fails closed as well: with no
  provider configured, the FlightSQL edge and the Quack front door refuse every connection,
  superusers included ("no authenticator is configured on this manager: every connection is
  refused"), where they used to trust the client, and the edge no longer logs `auth: OPEN`. A
  password login on such a service answers `401 invalid_credentials`, not `503 auth_disabled`.

- **`GET /api/profile/pools`: the pools you may connect to.** Any session or PAT (the endpoint
  joins the profile allowlist) gets
  `{"pools":[{"tenant":...,"tenantDb":...,"pool":...,"status":...}]}`, the field names and
  `status` values (`ready`, `disabled`) of `/api/pool/list` and nothing else: the pools of the
  caller's tenants (every tenant for a superuser) that the FlightSQL handshake's own decision
  admits (kill switches, user enabled, then the pool grant or the tenant's OPA; a superuser skips
  the pool step), narrowed by a PAT's `databases` and `pools`. A denied pool is omitted; an
  unavailable decision (the tenant's OPA unreachable) answers `503 authz_unavailable`. CLI:
  `qod profile pools`.

- **Starflow lists pools as the user.** A separate starlake-api change lists pools through
  `GET /api/profile/pools` with the user's own QoD session and drops its `QOD_API_KEY`,
  `QOD_SERVICE_USERNAME` and `QOD_SERVICE_PASSWORD` settings, so QoD, not Starflow, decides which
  pools a user sees. Until it ships, an older Starflow still lists pools for admins (its fallback
  to the user's session reaches `/api/pool/list`); non-admins get 403, as they do today without
  a key.

- **Security: OPA transport details now go to the manager log only.** When a tenant's OPA cannot
  decide (unreachable, timed out, a non-2xx status, a body over 1 MiB, no URL), the FlightSQL and
  Quack handshakes, every statement, the REST and MCP data tools and `GET /api/profile/pools`
  answered with the transport error, which could name a host, port or status. The tenant admin
  chooses the OPA URL, so that let a tenant probe whatever the manager's network reaches. They now
  answer "OPA unreachable or returned an error (see the manager log)" (still `UNAVAILABLE` /
  `503 authz_unavailable`), the same text `qod tenant opa-test` now shows a non-superuser, and the
  statement history (`/api/profile/statements`) records that text too. The cause is only in the
  manager's WARN line `OPA <connect|statement> error for tenant=<id>: ...`, where the bearer token
  is now masked.

- **BREAKING: nodes run qod-node instead of the DuckDB CLI.** Every node, on every backend, is now
  `qod-node` (native/qod-node): QoD's own executable on the unmodified official DuckDB release
  library, the host the node-side authorization below builds on. The spawn scripts hand it the init
  SQL on its stdin, never on disk; it runs it statement by statement and carries on past a failing
  one, as the CLI did, with no CLI dot-commands, and a failing statement is logged without DuckDB's
  `LINE n:` excerpt (init SQL can carry credentials). It reads the node token and the node key
  itself from the node's secret files and exits with its wrapper or on SIGTERM. Which binary:
  - a manager that starts nodes on its host (runtime local, or fleet with
    `QOD_FLEET_EPHEMERAL=local`) uses `QOD_NODE_BIN` when set, else the binary the jar bundles for
    Linux and macOS (x86_64, aarch64), installed beside the libduckdb it loaded; it refuses to boot
    without one, or on one whose `--build-info` names another node protocol or DuckDB release;
  - on Windows, `qod start`, `qod serve` and `run-jar.ps1` download the release's
    `qod-node-windows-<arch>.exe` (too large to bundle) and set `QOD_NODE_BIN`;
  - `qod fleet join` runs the copy the qod wheel bundles (or `--qod-node-bin`);
  - the Kubernetes node image ships the vendored binary and libduckdb in `/opt/qod-node`, and no
    DuckDB CLI.
  Operator action: restart every node after upgrading, and on Kubernetes pull this release's node
  image.

- **Security: BREAKING: every statement on a node runs for a principal the manager vouches for.**
  Before each statement it sends a node (a relayed client statement, a stamp prelude, a COMMIT,
  the health probe), the manager sends its own `CALL system.main.qod_session('<handle>')`: a
  session handle naming the principal (a user, a superuser, or the manager's system principal for
  probes, statistics, maintenance and merges), the node, the pool, the policy version, a
  single-use nonce and a 60 s expiry, signed with that node's own key. qod-node installs it on the
  connection, keeps one principal per connection, and refuses any statement, at its parse screen
  and again after binding, on a connection with no current principal. A refused handle drops the
  connection before the statement is sent (retryable). The health probe also sends a handle-less
  `SELECT 1`: a node that runs it does not enforce, and is marked unhealthy and never routed to.
  Each node's key is HMAC-SHA256 of the node-key secret and the node id, delivered as the secret
  file `QOD_NODE_AUTHZ_KEY` (with the id as `QOD_NODE_ID`, on Kubernetes in the pod's token Secret,
  in fleet mode in the assignment), never in argv or env. The node-key secret is
  `QOD_NODE_KEY_SECRET` (`quack-on-demand.nodeAuthz.keySecret`, at least 32 characters, else boot
  refuses) when set, else one value the first boot generates and keeps in the control plane
  (`qodstate_node_authz`, Liquibase `0047`), shared by every replica. Consequences:
  - Under HA, set `QOD_NODE_KEY_SECRET` the same on every replica, or leave it unset on all: a node
    whose key derives from another secret refuses the handles, and the health loop names that
    cause.
  - Changing it, or deleting the stored row, means restarting every node.
  - Trust boundary: unless `QOD_NODE_KEY_SECRET` is set, whoever can read the control-plane database
    (backups, dumps, read replicas, a SELECT-only role) can mint a handle for any principal on any
    node, on top of the credentials that database already stores. Protect it like the secret
    itself, or pin `QOD_NODE_KEY_SECRET` from an external secret store.
  - Every handle also names the replica that minted it (`QOD_INTERNAL_URL`, see "nodes call the
    manager back" below).
  - Operator action: restart every node after upgrading. A node an earlier release started does
    not know `qod_session` and is never routed to.

- **Security: BREAKING: the nodes decide every tenant statement on what DuckDB resolved.** Each
  node (qod-node, node protocol 6) now judges a statement of a user who is not a superuser on the
  plan DuckDB bound for it, before it runs: the tables, views and columns it reads or writes, the
  functions and settings it calls, the files it names. It asks the manager replica that minted the
  session for a verdict (`POST /api/internal/authz/decide`, signed with the node's key, never in
  the OpenAPI), and the replica answers from the same grants (or the tenant's OPA policy), the same
  function and setting classification and the same file rules. Verdicts are cached
  on the node for 60 s (an OPA tenant's for its OPA cache TTL) and dropped as soon as a grant,
  membership, ACL setting or data folder changes (`qodstate_tenant.policy_version`, Liquibase
  `0050` and `0054`); an OPA tenant's policy change, which bumps nothing, takes effect as those
  verdicts expire. The node is the only check: the gateway's own screens and table-ACL check are
  gone, and so is `QOD_ACL_ENABLED` (see "Breaking" below). Consequences:
  - A manager that ran with the ACL off to let tenant users read everything must grant them first:
    the node refuses any statement no grant covers (the built-in `qod_all_tables` role,
    `*.*.* ALL`, is what an omitted `--role` gives a new user).
  - Plain views run with the reader's rights (the reader needs a grant on what the view reads);
    secure views, which only superusers create, run with their owner's.
  - Node refusals read `QoD: <reason>`. A statement refused because no verdict could be had in time
    (the replica restarted, is down or unreachable from the node) reads `QoD: authorization
    unavailable, retry` and is retryable for a single statement: FlightSQL answers it `UNAVAILABLE`
    (every other node refusal stays a permanent error), and the native front door relays the
    node's message. Clients
    may retry it as they retry a transient failure.
  - A fresh FlightSQL query costs two verdicts (its schema probe and the statement), about 1.4 ms
    end to end on one host (0.7 to 0.9 ms per verdict); a cached one adds about 0.3 ms per
    statement on the node. Bearer-token
    sessions share no verdict across tokens.
  - Superusers and the manager's own work are not decided: their statements are still described,
    and the node's local refusals apply (statement shapes the node cannot describe, and `SET` /
    `RESET` of `disabled_optimizers`, `enable_optimizer`, `debug_disable_optimizer`,
    `quack_authentication_function` and `quack_authorization_function`, refused to every principal:
    `QoD: <name> cannot be changed`).
  - Operator action: restart every node after upgrading. A node started by an earlier release, or
    running a qod-node of an earlier node protocol (a Kubernetes pod kept across the upgrade, a
    fleet server on an earlier wheel, an image built from stale binaries), is never routed to on
    any backend: session handles are now version 3, and such a node refuses every one, the health
    probe's included, so it stays unhealthy. Release note: the vendored qod-node binaries
    (`native/qod-node/binaries/`, the qod wheel's bundled copies for `qod fleet join`, the Windows
    downloads and the Kubernetes node image) move to node protocol 6 with this release; a manager
    that starts nodes on its host refuses to boot on a binary of another protocol, `qod fleet join`
    refuses to run one (exit 2), the node image build fails on one, and protocol 6 nodes refuse an
    init stream without this release's nonce line.

- **BREAKING: statements tenant users can no longer run.** To keep the node's decision sound, a
  user who is not a superuser is refused:
  - any function the classification does not list, anywhere in the statement or in a view,
    macro or stored expression it reaches: `QoD: function <name> is not classified` (a misspelled
    function reads that way too); a macro a superuser created, and a macro in any catalog named like
    a built-in (which also makes the built-in macros calling that name unreadable), until it is
    called as `system.main.<name>` or the macro is dropped or renamed;
  - a plain view whose body calls a user macro, an unclassified or superuser-only function,
    the `histogram(<table>, <column>)` table macro, or a `query()` with a computed argument or one
    that runs a statement other than a query, or that nests views more than 16 deep;
    a table whose generated column, column default, CHECK constraint or trigger does the same (it
    becomes unreadable or unwritable for users);
  - a secure view whose definition names a table, function, macro, type or sequence without
    qualifying it, reads a plain view or a user-defined type, advances a sequence, calls
    `current_setting()`, or uses `query()` or a time-travel read; and any secure view read while the
    session holds a temporary view, macro or type (DuckDB's own dynamic-PIVOT types and temporary
    indexes excepted), a `SET VARIABLE` variable, a session setting it changed other than `schema` /
    `search_path` (a client that sets `TimeZone` on connect included), or a search path other than
    the session's default (a `USE` of another schema): `QoD: statement uses a secure view while the
    session ..., which QoD does not support`, for as long as the session holds that state. Superusers write secure views fully qualified, over base tables and other secure views
    only;
  - `CREATE MACRO`, `CREATE` / `DROP SECRET` in any storage, `ATTACH`, `IMPORT` / `EXPORT
    DATABASE`, `CONNECT`, `DESCRIBE (<query>)` / `SUMMARIZE (<query>)`, a PRAGMA off a read-only
    list, `current_setting()` of any setting, the catalog-wide listings nothing filters yet
    (`duckdb_constraints()`, `duckdb_indexes()`, `duckdb_sequences()`, `duckdb_triggers()`,
    `duckdb_types()`, `duckdb_functions()`, `duckdb_dependencies()`), and `SET` / `RESET` of the
    `s3_*`, `external_file_cache_*`, secret, certificate, proxy, HTTP client and cache settings;
  - a file named in a table position (`FROM 'x.parquet'` is now "table not found": use the reader
    function);
  - `ALTER TABLE ... ADD COLUMN ... DEFAULT <expr>` without an update grant on the table: it is
    judged as DuckDB's own ADD COLUMN and UPDATE, so it needs `update` as well as `alter`.
  Residuals, not refusals: a constant argument DuckDB folds while binding is evaluated before a
  refusal (no value reaches the client), and a wildcard grant (`*.*.*`) never covers a federated
  catalog (grant it by its alias).

- **DESCRIBE, SHOW, SUMMARIZE and computed file names keep working for tenant users.** The gateway
  answers a tenant user's `DESCRIBE <t>`, `SHOW <t>`, `PRAGMA table_info('<t>')` / `show`,
  `SUMMARIZE <t>` and `SHOW TABLES` with equivalent SELECTs over the filtered listings plus a read
  of the object, so they need a read grant on it and honor row filters and masks. DESCRIBE's `key`
  and table_info's `pk` are NULL; on an OPA tenant these answers are empty and SUMMARIZE is refused
  (the listings are narrowed by QoD grants). A file location computed from constants
  (`read_csv('s3://b/in/' || strftime(today(), '%Y%m%d') || '.csv')`, `COPY t TO (<expression>)`)
  is evaluated by the node as the user and judged as the literal it yields (at most 4 KiB). Inside
  a native front door transaction the evaluation runs on the transaction's own link, and a failing
  one (or a NULL or non-text value) aborts the transaction as DuckDB would. Under the FlightSQL
  prepare probe a computed location and a SUMMARIZE are evaluated twice. SUMMARIZE over a
  row-filtered table, refused before, now runs through the filter.

- **Security: BREAKING: files by path only where the user may reach, with S3 keys of the user's
  own.** A tenant user (`*.*.* ALL` included) reads or writes a file by path only
  through a file reader or `COPY`, and only:
  - under an `s3://` scope they registered keys of their own for: `qod profile s3 add <scope>
    --access-key-id ... --secret-stdin` (or `--secret-prompt`; `--session-token-stdin`,
    `--endpoint`, `--url-style`, `--region`), `qod profile s3 list|remove`, REST `POST
    /api/profile/s3/{list,add,remove}`, the profile page. The node signs that user's requests with
    those keys only, as connection secrets of that user's own connection, fetched per connection
    from the manager (`POST /api/internal/authz/credentials`). A tenant admin lists and removes
    their users' keys (`qod user s3 list|remove`, `POST /api/user/s3/{list,remove}`, the admin user
    view) but never adds one; MCP has `list_my_s3_credentials` and `remove_my_s3_credential` only.
    At most 32 per user; secrets are write-only and never in a manifest (users enter them again
    after an import); audit actions `user.s3.add` / `user.s3.remove`. An endpoint other than AWS's
    must be listed in `QOD_USER_S3_ALLOWED_ENDPOINTS` (`quack-on-demand.userS3.allowedEndpoints`,
    empty = AWS only). New table `qodstate_user_s3_credential` (Liquibase `0052`);
  - or under a local folder the tenant authorized: `qod tenant location add <tenant> <folder>`,
    `list`, `remove`, REST `POST /api/tenant/location/{list,add,remove}`, MCP
    `list_tenant_locations` / `add_tenant_location` / `remove_tenant_location`, the tenant page,
    manifest `tenants[].locations`; superusers and the tenant's admins; the folder is absolute and
    under `<QOD_TENANT_FILES_ROOT>/<tenant id>/` (`quack-on-demand.tenantFiles.root`; unset, the
    default, authorizes no local folder). New table `qodstate_tenant_location` (Liquibase `0051`).
    Windows nodes admit no local folder. The node resolves a path's deepest existing folder,
    symbolic links included, but does not judge links below it: through a glob segment or a COPY
    with `PARTITION_BY`, `PER_THREAD_OUTPUT` or `OVERWRITE`, a link inside an authorized folder can
    lead out of it, into any tenant's data folder too, and a COPY with `OVERWRITE` then deletes
    files under the link's target. Operator action: keep tenant folders free of symbolic links,
    uploads that preserve links (`rsync -a`, some SFTP clients) included; users cannot create links
    with SQL.
  A database's data folder, any tenant's, is never reachable by its path (a scope at or under one
  is refused when added, `400 scope_in_data_folder`), only through a symbolic link below a tenant
  folder (above). Any other scheme (`http(s)`, `gs`, `az`, `r2`) is
  refused. Before, file access was superuser-only while the ACL validated and open to everyone with
  the ACL off. Users' keys travel from the manager to the nodes signed, not encrypted: keep
  manager-to-node traffic on a private network. They are stored in plaintext in the control-plane
  database (`qodstate_user_s3_credential.secret_access_key` and `session_token`), so its backups and
  replicas carry every user's keys: protect them accordingly. Operator action: set `QOD_TENANT_FILES_ROOT` and
  `QOD_USER_S3_ALLOWED_ENDPOINTS` as needed, and tell tenant users that loading their own files now
  starts with `qod profile s3 add`.

- **Security: BREAKING: the nodes' own S3 credentials no longer sign users' requests.** Nodes open with
  DuckDB's external file cache and HTTP metadata cache off (both are shared across connections), no
  longer hold the unscoped `quack_s3` secret (the data path's secret is scoped to the data path and
  its branches and names every key), reset the S3 settings httpfs copied from `AWS_*` /
  `DUCKDB_S3_*` environment variables, and turn `aws_default_credentials` off. Non-superusers may
  not create or drop secrets, change those settings, or `ATTACH`. So the manager's `QOD_S3_*` keys
  (or the instance's credential chain) now sign only a database's own data path: a superuser read
  of another bucket, and a trusted initSql or `sql` federation setup that read one with the node's
  keys, now finds no secret. Operator action: superusers register their own keys (`qod profile s3
  add`) or create a scoped secret; an initSql that reads other buckets needs its own `CREATE
  SECRET`.

- **Iceberg tables on S3 read with users' own S3 keys are read-only through QoD, for superusers
  too.** A catalog that neither vends credentials nor has AWS credentials of its own now reads its
  tables with each reading user's own S3 keys, which qod-node installs as connection secrets, and
  DuckDB's Iceberg extension (v2.0.0) commits its manifest files without connection secrets, so a
  write fails with HTTP 403 at commit, a superuser's too. This lasts until upstream duckdb-iceberg
  signs its commits with connection secrets. The raw files of a warehouse bucket are not data
  folders QoD knows: a user holding keys for it can read them directly.

- **BREAKING: extension settings are fixed when a node starts.** `allow_community_extensions`,
  `allow_unsigned_extensions` and `autoinstall_known_extensions` are false on every node, set before
  its database opens, so no init SQL or session can turn them on. To allow one, set
  `QOD_NODE_ALLOW_COMMUNITY_EXTENSIONS`, `QOD_NODE_ALLOW_UNSIGNED_EXTENSIONS` or
  `QOD_NODE_AUTOINSTALL_KNOWN_EXTENSIONS` to `true` on the manager (`quack-on-demand.nodeExtensions`;
  the Helm chart has no value for them, use its `env`); it applies at each node's next start. A
  statement that relied on DuckDB downloading a known extension now fails: install it at node start
  (`INSTALL <name>;` in a database or pool `initSql`). Nodes install httpfs and avro themselves,
  before the database's `initSql`, so an `extension_directory` or `custom_extension_repository` set
  there does not apply to those two (an air-gapped mirror, or a pod whose HOME is fresh at every
  start, fetches both from DuckDB's default repository); quack installs after the trusted init
  statements that set those. Every node also runs
  with DuckDB's `remote_pushdown` optimizer off (restored after the init SQL if it dropped it).

- **Security: BREAKING: a tenant admin's `initSql` runs under an allowlist.** A database's or pool's
  `initSql` written by a superuser (or by the manager: `qod serve`, a manifest import, a branch) runs
  as written; one written by a tenant admin runs statement by statement on the node and keeps only
  `SET` / `RESET` of 15 resource and session-default settings to a literal (`memory_limit`,
  `threads`, `timezone`, ...), read-only PRAGMAs, and `INSTALL` / `LOAD` by bare name of 21 DuckDB
  extensions; every other statement is skipped (the node log names its position, never its text).
  Such a write is refused up front with `400 init_sql_refused` naming each refused statement's
  position and reason; where the manager cannot check it (Kubernetes, fleet without
  `QOD_FLEET_EPHEMERAL=local`) it is accepted with an `initSqlWarning`. A tenant admin's text holds
  at most 64 KiB, and no initSql may contain `qod:untrusted-`. Responses carry `initSqlTrusted`;
  manifests carry it too. New: `POST /api/pool/setInitSql`, `qod pool set-init-sql`, MCP
  `set_pool_init_sql` and the pool page's editor, under the same rule. Upgrade: Liquibase `0053`
  marks every non-empty initSql not written by `qod serve` untrusted, and boot WARNs once per
  database or pool that would lose statements; a superuser re-saving the text unchanged (`qod
  database update --init-sql ...`, `qod pool set-init-sql ...`) trusts it again. Restart the nodes
  after that.

- **Security: BREAKING: `sql` federation sources are superuser-only.** Creating or changing a
  federated source of type `sql` (free-form `setupSql`) answers `403 superuser_required` to a tenant
  admin on every path (REST, MCP, CLI, manifest import); typed sources (Postgres, MySQL, Iceberg
  REST) are unchanged. Existing `sql` sources keep running, and boot WARNs once per one whose author
  is unknown (a superuser re-saves it unchanged, or deletes it). Every `{{secret.NAME}}` in a `sql`
  template must now sit inside a plain single-quoted literal: a save otherwise answers `400
  invalid_federated_source` naming the placeholder (`E'...'`, dollar quoting and `$` outside literals
  are refused as well, since they are not judged). A template stored before keeps an unquoted
  placeholder only when its value is a plain token (letters, digits, `_`, `.`, `-`) that no quote or
  letter touches, such as a port; otherwise that source is left out of the node's setup with a WARN,
  and boot lists each such template. Operator action: quote the placeholders of those templates
  and save them again as a superuser. A database's `objectStore` values and an Iceberg REST
  source's fields now refuse line breaks when they are written.

- **BREAKING for fleet mode and hand-written Kubernetes manifests: nodes call the manager back.**
  Every handle carries the URL of the replica that minted it (`QOD_INTERNAL_URL`,
  `quack-on-demand.nodeAuthz.internalUrl`), which nodes call for their verdicts, on the node verdict
  listener's port (see "Limits on unauthenticated work" above). Its default is
  `http://<QOD_POD_IP>:<internal port>` when the pod IP is set, else
  `http://127.0.0.1:<internal port>`. The manager now refuses to boot:
  - in fleet mode without `QOD_INTERNAL_URL`: set it next to `QOD_RUNTIME_TYPE=fleet` and
    `QOD_FLEET_JOIN_TOKEN`, to this replica's own plain `http://` address on the servers' private
    network and the verdict listener's port (under HA one per replica, never a load balancer);
    `docker-compose.fleet.yml` sets `http://host.docker.internal:20901` (`MANAGER_INTERNAL_PORT`) and
    publishes that port on every host interface, like the ports beside it, so keep it off any network
    clients are on;
  - on Kubernetes with a loopback decide URL: the Helm chart sets `QOD_POD_IP` from the downward API
    (and fails on `env.QOD_POD_IP`, on `env.QOD_INTERNAL_PORT`, or on `env.QOD_INTERNAL_URL` at any
    replica count); a hand-written manifest must set `QOD_POD_IP` from `status.podIP`, or
    `QOD_INTERNAL_URL`;
  - on any runtime with a URL qod-node cannot call (not lowercase `http://`, user info, a query,
    a bad port), or an explicit one naming the REST port.
  Boot prints `node decide URL: <url> (listening on <host>:<port>)`. With `networkPolicy.enabled`, the
  chart's policies now let node pods reach the manager pods on TCP 20901 whatever
  `networkPolicy.ingressFrom` says (the verdict listener, where every call authenticates with the
  node's key), in the release namespace only. A node host
  name in `QOD_INTERNAL_URL` is resolved once per 30 s by each node. Fleet servers must run this
  release's `qod fleet join`: the assignment's `dbInitSql` is gone (the manager's resource SETs are
  `resourceSql`, the tenant's initSql rides its own secret files with its trust), and an older join
  process would run a node without it.

- **Manager modules must be recompiled against this core** (`Tenant` gained a field, and
  `AuthzRequest`, `ExecCaller` and `PoolSupervisor.authorizeHandshake` take
  `superuserAdmissible` with no default: a module that builds one or calls it passes it).
  `ManagerContext.scopeOf` resolves every credential to a `SessionScope`, and an absent or
  unresolved one is `NoAccess`, never trusted.

### Breaking

In-engine authorization, Phase D: the node decides every statement alone.

- The gateway's text screens (DuckLake catalog internals, node settings, CHECKPOINT, triggers,
  files, lockdown, writes into read-only catalogs) and its table-ACL check (`PostgresAclValidator`,
  `OpaValidator`, `StatementValidator`) are gone: every table, function, setting and file is judged
  by the node, on the plan DuckDB bound. The manager keeps only the parse screens the column and row
  policy rewriters depend on, for principals holding such policies.
- DuckDB's built-in catalog views are refused to every non-superuser, as the gateway refused or
  grant-gated them before: `pg_catalog`'s (`pg_tables`, `pg_views`, `pg_attribute`, ...),
  `sqlite_master` and the parenless `duckdb_tables` / `duckdb_views`, however they are named (bare,
  `pg_catalog.`, `system.`), in a `query()` string, a `query_table()` name or a view's body too; a
  grant covering them (such as `*.*.*`) no longer admits them. The filtered listings stay:
  `information_schema.schemata` / `tables` / `columns` / `views` named so in the statement itself,
  and `duckdb_schemas()` / `duckdb_tables()` / `duckdb_views()` / `duckdb_columns()`.
  `system.information_schema.*`, a bare `tables` through a search path set to `information_schema`,
  and a string naming a listing (`query('... information_schema./**/tables')`) are refused.
  DuckDB's SHOW family is refused the same way, at top level or nested (a subquery, a CTE, a
  `query()` string): bare `SHOW` and `DESCRIBE` / `DESC`, `SHOW TABLES FROM ...`, `SHOW SCHEMAS`,
  `SHOW DATABASES` and `SHOW VARIABLES` (`SELECT * FROM duckdb_variables()` lists the session's
  variables instead). A top-level `SHOW TABLES` / `SHOW ALL TABLES` keeps working
  for every tenant user, answered from the filtered listings, and `DESCRIBE <table>` of a granted
  table keeps working. Two refusals are deliberate, to fail closed: a CTE named like a built-in
  view (`WITH pg_tables AS (...) SELECT * FROM pg_tables`), and a user's plain view over
  `information_schema` (a secure view, created by a superuser, still reads it). The filtered
  `information_schema` listings and `duckdb_tables()` and its siblings now pin each grant to the
  catalog it covers: a grant on `lake.main.*` no longer lists another attached catalog's `main`
  objects or their view SQL; a grant naming a federated catalog (`pgsrc.public.*`) lists that
  catalog's objects, in `information_schema`, FlightSQL GetCatalogs / GetDbSchemas / GetTables and
  `DESCRIBE pgsrc.public.t`; a wildcard catalog (`*.*.*`) lists the pool's own catalog, the one it
  covers on the node, never a federated one.
- `QOD_ACL_ENABLED` / `quack-flightsql.acl.enabled` is removed: enforcement is always on, and the
  manager refuses to start while the variable (any value, empty included) or the path is set.
- `QOD_ACL_FILTERED_METADATA` / `quack-flightsql.acl.filteredMetadata` is removed: a tenant user's
  catalog listings are always narrowed to the objects the user is granted (an RO grant on
  `information_schema` gives a principal unfiltered listings), also on installs that ran with the
  ACL or the filter off; the manager refuses to start while it is set.
- `QOD_ACL_DIALECT` / `quack-flightsql.acl.dialect` (the whole `quack-flightsql.acl` block) is
  removed; the manager refuses to start while it is set.
- Per-pool lockdown is removed: `POST /api/pool/setLockdown`, the `lockdown` field of
  `POST /api/pool/create` (ignored when sent), `lockdown` and `lockdownEffective` on pool responses,
  `qod pool set-lockdown`, `qod pool create --lockdown`, MCP `set_pool_lockdown` and `create_pool`'s
  `lockdown`, the UI's lockdown badge and selector, the manifest pool field (ignored on import), the
  audit action `pool.setLockdown`, `QOD_NODE_LOCKDOWN` / `quack-flightsql.nodeLockdown` (the manager
  refuses to start while it is set), the Helm `security.nodeLockdown` and `security.aclEnabled`
  values, the banner's NODE LOCKDOWN line and the column `qodstate_pool.lockdown` (Liquibase `0055`,
  one-way). No node runs `disabled_filesystems` any more; extension settings follow
  `QOD_NODE_ALLOW_*` / `QOD_NODE_AUTOINSTALL_KNOWN_EXTENSIONS` on every pool.
- Fleet: the heartbeat reply's `lockdownSql` is gone and the spawn scripts no longer read it (an
  older `qod fleet join` still works).
- The startup banner's SQL ACL line is now constant (`ENFORCED on every node (QoD grants, or the
  tenant's OPA in opa mode)`), the NODE LOCKDOWN line and the `node lockdown: enabled|disabled` boot
  log line are gone, the configuration page and generated configuration docs lose the three
  `quack-flightsql.acl.*` keys and the lockdown key, and `GET /api/audit/actions` no longer lists
  `pool.setLockdown` (stored audit rows keep it).
- Every node must restart: node protocol 6 and session handle v4; earlier node images, vendored
  binaries and fleet wheels do not work with this manager.
- Upgrade the `qod` CLI with the manager: an older `qod serve` always exports `QOD_ACL_ENABLED`,
  which this manager refuses (`qod serve` no longer sets it). A value stored by `qod setup --set`
  is removed with `qod setup --unset QOD_ACL_ENABLED` (likewise the others above).
- Under HA, upgrade every replica together (scale to one, or a `Recreate` rollout): Liquibase `0055`
  drops a column the previous release reads.
- Plain views run with the reader's rights (spec decision 4): a plain view over a DuckLake metadata
  catalog can be created by a user who may create in the schema, but every read through it by
  anyone but a superuser is refused ("... is DuckLake catalog metadata, which only superusers
  reach").
- Read-only federated catalogs refuse writes, DDL, ATTACH and DETACH to every principal, superusers
  included (`QoD: catalog <alias> is read-only`). Not covered: a superuser's raw passthrough
  (`postgres_execute`, `postgres_query`, `mysql_*`), a maintenance function taking a catalog name,
  an ATTACH of the same source under another alias, CHECKPOINT / VACUUM (all superuser-only).
- Trigger DDL is superuser-only: tenant admins lose it.
- Superusers may now set parser and credential settings (`redact_http_logs`, ...), run
  `IMPORT DATABASE` and `shell_history()`, and are unrestricted on every pool (lockdown used to
  restrict them too).
- Tenant users are now refused `LOAD` of an installed extension by bare name, `pg_get_viewdef`
  (`*.*.* ALL` included: it would print every view's SQL), `current_setting()`, `duckdb_memory()`,
  `SET s3_*` and `SET pg_oauth_token`.
- A node refusal is a denial: FlightSQL `UNAUTHORIZED` (was `INVALID_ARGUMENT`), reason
  `access denied: Permission Error: QoD: ...`, history status `denied`, a `data-denial` audit event
  (with no `denied`, `authz_source` or `opa_decision_id` key). The gateway's refusal wordings
  (`node: ...`, `catalog: ...`, `trigger: ...`, `lockdown: ...`, `read_only_catalog: ...`,
  `lacks grants`) are gone; on the native front door the recorded node error carries its type.
- `qod tenant opa-test --sql` (`POST /api/tenant/opaTest` with `sql`) runs the statement through a
  node of the pool, as the named tenant user, and returns the input the node would send OPA
  (`client.edge` `node`, accesses with `kind`, `columns` and `via`, `locations`, never
  `statement.text`; names resolved on the pool's real session path). It needs a running pool and
  never wakes one (`409 pool_not_running`), takes one statement (`400 single_statement_required`),
  an OPA tenant (`400 opa_mode_required`) and a tenant user (a superuser is `400
  refused_before_opa`); a statement with no table or location for OPA to decide on is `400
  nothing_to_authorize`, and a node that cannot reach the manager is `503 authz_unavailable`.
- OPA: the `statement` rule is asked only by the node, with the accesses' new `kind`, `columns` and
  `via` and the statement's `locations`; the gateway's parser-extracted statement input is no longer
  sent, and no input carries `statement.text` (`--send-statement-text` has no effect). Existing Rego
  must handle `via`, or reads through a secure view are denied.
- A client data scan (`INSERT ... SELECT * FROM <client table>`) is refused off the native front
  door for every caller, superusers included.
- For a principal the metadata filter narrows, a COPY the manager cannot read alone (in a batch,
  under EXPLAIN or PREPARE, from a SHOW / DESCRIBE / SUMMARIZE) is refused.
- A multi-statement submission the node refuses as "authorization unavailable" is no longer
  retryable: FlightSQL `INVALID_ARGUMENT`, "not retryable as a whole: the statements before the
  refused one may have run". A single statement is unchanged.
- A CREATE VIEW / CREATE TABLE AS / CREATE MACRO, PREPARE or EXPLAIN holding a computed file
  location is no longer evaluated at submission (a stored definition would freeze today's value):
  the node refuses it as written. Queries, SUMMARIZE, PIVOT, UNPIVOT, COPY, INSERT, UPDATE, DELETE
  and MERGE still are.
- Both spawn scripts refuse a DuckLake or duckdb-file node with no data path (`fatal: kind=<kind>
  needs a dataPath, ...`) instead of defaulting to a developer path: set the database's `dataPath`
  or the default metastore's.
- The manager now reads `QOD_AUTHZ_DECIDE_TIMEOUT_MS` and `QOD_AUTHZ_CACHE_ENTRIES` and refuses to
  start on a value outside qod-node's ranges (1 to 60000, 0 to 10000000).
- A FlightSQL session's prepared statements are dropped when the session ends, and one left unused
  for the session TTL (`QOD_SESSION_TTL_SEC`, default 1 h): using it then answers "no such prepared
  statement", so the client prepares again.
- Developers: `scripts/dev/gen-duckdb-setting-scopes.py` and `DuckDbSettingScopes` are gone. A
  developer shell exporting a removed variable fails every in-process boot test (run them under
  `env -u`). Manager modules must be recompiled (constructor changes: `FlightSqlRouter`,
  `NodeKeys`, `QuackHttpAdapter`, the backends, `MetricsBindings`, `FederatedSourceHandlers`, ...).

### Added

- Decision metrics: `qod_authz_decisions_total{tenant, kind=plan|screen,
  outcome=allow|refuse|unavailable, mode=qod|opa}` and `qod_authz_decide_duration_ms{kind}`
  (milliseconds, buckets 0.5 to 5000; Prometheus exports `_bucket`, `_count`, `_sum` and `_max`).
  Dry runs are not counted.
- Per-node authorization metrics from the health probe, exported by the HA leader only (a single
  manager always leads), on Prometheus scrapes:
  `qod_node_authz_{plan_cache_hits,plan_cache_misses,decide_calls,decide_unavailable,decide_refused,local_refusals,screen_calls,verdict_cache_evictions}_total{tenant, pool, node}`
  and the gauges `qod_node_authz_verdict_cache_size` and `qod_node_authz_credential_sets_size`.
- Cache metrics per replica: Micrometer's `cache_size`, `cache_gets_total{result}`,
  `cache_evictions_total`, ... with `cache` = `qod_minted_handles`, `qod_issued_handles`,
  `qod_dry_run_results`, `qod_effective_sets`, `qod_opa_decisions` (the last while
  `QOD_OPA_CACHE_TTL_SEC` > 0), and `qod_cache_capacity{cache}`, the configured bound.
- Node table function `system.main.qod_authz_stats()` (one row of counters and cache sizes since
  node start; the manager's system principal only).
- `QOD_AUTHZ_HANDLE_CONTEXTS_MAX` (`quack-on-demand.nodeAuthz.handleContextsMax`, default 200000,
  at least 1000, boot refused below): the session handle contexts a replica keeps, each for 360 s,
  which caps it at about this / 360 tenant statements per second. Raise it when
  `cache_evictions_total{cache="qod_minted_handles"}` rises.
- The node decide limits (`quack-on-demand.nodeAuthzLimits`, `QOD_AUTHZ_DECIDE_TIMEOUT_MS`,
  `QOD_AUTHZ_CACHE_ENTRIES`) are forwarded to every node on every runtime: local spawn, Kubernetes
  pods and fleet nodes (the fleet assignment's new `authzLimits`). Before, Kubernetes pods and fleet
  nodes always ran qod-node's defaults.
- A wildcard grant (`*.*.*`) now covers DuckDB's `memory` catalog on a memory database's own pool and
  a database attached under a custom alias (a `qod serve` `.duckdb` file under its stem).
- Literal `query('<sql>')` and `query_table('<name>')` are admitted to users and judged on what they
  bind; a batch that moves the schema or search path, quoted names holding a dot and two-part names
  headed by an attached catalog are admitted to principals without column or row policies, judged as
  DuckDB binds them.
- Tenant users may read the change data of tables they may read: the data diff and branch change
  counts (`ducklake_table_changes` / `_insertions` / `_deletions` naming the table by literals) are
  judged as a read of that table; refused under column or row policies.
- `UNDROP TABLE [schema.]t [AS new_name]` in SQL (both doors and `qod sql`; part of the SQL admin
  dialect, `QOD_SQL_ADMIN_ENABLED`, on by default): any user recovers a dropped table as themselves,
  with a read grant on its last name (held by no live table or view) and DDL in the schema. Names
  compare without case. Refused inside an open transaction: its recovery commits on its own, so a
  ROLLBACK could not undo it.
- Self-service undrop: regular users list and recover their own dropped tables from the profile
  page, `qod profile recoverable` / `qod profile undrop`, and MCP `list_recoverable` /
  `undrop_table`.
- OPA: a node decision's access carries `history` (`renamed`, `dropped`, `replaced`) for a DuckLake
  read across such a change; an earlier-snapshot or change-feed read of an unchanged table is not
  told apart from a current read (examples/opa/README.md).
- Module SPI: `ManagerContext.systemSql` (required) runs one statement on a pool as the manager's
  system caller, for a module's own provisioning statements, never SQL a user supplied; each is
  labelled `module:<name>` in statement history and audited as `module.sql`, both shown to the
  tenant's admins with the statement's values masked (as the stdout audit sink masks them).

### Fixed

- Security: reading a DuckLake table at an earlier snapshot (time travel, the data diff, branch
  counts, undrop) is judged on the table as it is now: a table renamed since is no longer covered
  by the grant on the table that took its old name; a table replaced since (CREATE OR REPLACE, a
  restore) keeps its history under its current grant; a dropped one is readable on its last name's
  grant while no live table or view holds that name. Users with column or row policies are refused
  all three.
- Security: branch change counts (`GET /api/branch/.../changes`, MCP `branch_changes`) ran as the
  manager's system caller, so anyone allowed to use a branch read insert, delete and update counts
  of tables they hold no grant on. They now run as the requester, as the "REST and MCP data
  statements run as their caller" entry above says. A table whose count the node refuses them, or
  whose count fails, is no longer a fake 0: it carries `countsUnavailable: true` (its zeros are no
  counts). A proposal's reply (REST, MCP `propose_merge`) counts as the proposer too. The summary
  stored on the merge row is still counted as the system caller, but `get`, propose and merge
  replies show its per-table counts to superusers only; anyone else, tenant admins included (the
  nodes judge them by their grants), gets them zeroed and flagged `countsUnavailable`.
- The restore dry run (REST `POST /api/catalog/restore` with `dryRun`, MCP `restore_snapshot`)
  counts as the requester instead of the system caller; a table they may not read answers 403
  `acl_denied`.
- A revoke now reaches open FlightSQL and native sessions on their next statement (inside an open
  native transaction too, which it ends: "transaction aborted: <reason>; ROLLBACK to continue"); a
  re-grant restores them without a reconnect; a user disabled, deleted or without the pool is
  refused on the next statement, and a control-plane outage during that check is a retryable
  `UNAVAILABLE`.
- A federated source's read-only flag and new aliases apply on the next statement instead of within
  60 s (on HA peers, at the `qod_topology` NOTIFY or the next snapshot refresh).
- On the native front door, a client transaction whose node leaves the pool (scale down, failure,
  restart) is ended: every later statement answers "transaction aborted: the transaction's node
  left the pool; ROLLBACK to continue" until ROLLBACK, where before the next statement autocommitted
  on another node.
- A user S3 credential whose endpoint is no longer in `QOD_USER_S3_ALLOWED_ENDPOINTS` stops being
  served at the next statement (one WARN per credential, never a key).
- Before the user S3 credential cache's first successful load, users' statements answer "S3
  credentials unavailable, retry" (retryable) instead of a location refusal.
- A restore (a peer's NOTIFY, the HA snapshot refresh, a recovery, a manifest import) no longer
  publishes caches while one of this replica's own mutations runs: it waits up to 5 s, else it is
  skipped with a WARN and runs at the next local mutation, NOTIFY or snapshot refresh. A slow
  database creation (catalog creation and DuckLake init run inside the mutation) skips restores that
  way, and the owed restore then runs on the next request's thread.
- A failed user S3 credential write is logged by exception class and SQLState only; the policy
  version and credential cache refresh failures name the SQLState.
- A tenant-db missing from the read-only catalog lookup fails the statement instead of caching "no
  read-only catalog" for 60 s.
- A transport retry of a statement is in the kill registry from before its send, under the
  client's text, so a revoked token stops it.
- The location rules WARN once, naming the database, when a data path cannot be placed (which
  refuses every tenant's local file locations).
- A refused unauthenticated request whose body is left unread (chunked, over 1 MiB,
  `Expect: 100-continue`) is answered `Connection: close`.
- Under HA, a tenant's SSO settings change applies on every replica, and a removed override falls
  back to the global sign-in chain on every replica.
- The manager no longer keeps per-node, per-client and per-pool bookkeeping (latency rings, engine
  stats, schema-init flags, audit rate-limit keys, single-manager pool locks) for nodes, clients and
  pools that are gone; HA peers also forget the load figures of nodes another replica removed.
- `qod_node_authz_*` are exported by the HA leader only, so `sum by (node)` no longer multiplies by
  the replica count.
- Drain waits for in-flight statements before stopping a node, on FlightSQL and the native front
  door (#161, thanks `ItsM0rty`). The wait is bounded by the new `QOD_POOL_DRAIN_TIMEOUT_SEC`
  (default 20 s).
- A lone `USE`, `SET`, `VACUUM`, `CALL` and other statements with no count work again over the
  Arrow Flight SQL JDBC driver, and run once (#170). Since 0.10.0 the driver sent them through
  DoPut, the edge acknowledged a count of -1, and the driver read that as "open a result set". On a
  plain statement this failed, and the client saw `Failed to successfully execute query after 5
  attempts` for a statement that had succeeded ten times, so `INSERT ... RETURNING <text>` on a
  catalog that allows it wrote ten rows. A prepared statement hit a null `signature` instead,
  `DROP TABLE` included. The edge no longer acknowledges -1: a DoPut client reads `Count` when the
  result is DuckDB's `Count`, 0 for a `Success` answer, and otherwise the number of rows. So a
  `RETURNING id` no longer reports its first id as the count, nor a read its first number. Over
  JDBC these statements return no rows: an `executeQuery` of `CALL`, `EXPLAIN ANALYZE` or a batch
  answers `Statement did not return a result set`, after running once.
- A FlightSQL write now answers only after its commit (#170). The edge sent the `Count` row first,
  and the Arrow JDBC driver returns from `executeUpdate` once it holds that row. The next statement
  could therefore run before the commit (`Table with name ... does not exist` right after the
  `CREATE TABLE AS` that made it, which had looked like an effect of `setAutoCommit`), and a failed
  commit reached nobody: a rolled-back write looked like a success. A JDBC client now gets the
  failure as a `SQLException`.
- Behaviour change over the Arrow JDBC driver: a plain write is now a real update (#170).
  `Statement.executeUpdate` returns its row count instead of -1, and `Statement.execute` returns
  `false` with the count in `getUpdateCount`, instead of a result set holding a `Count` row. So an
  `executeQuery` of a write now answers `Statement did not return a result set`, after running
  once: a client reading that `Count` row must use `executeUpdate`. `GetFlightInfo` and `GetSchema`
  still advertise `Count`, so ADBC is unchanged; only the Prepare answer has zero fields. ODBC reads
  the same two, but this was not tested against the ODBC driver or Power BI.

### Contributors

Thanks to the external contributors whose work ships in this release:

- [@ItsM0rty](https://github.com/ItsM0rty) (#162)
- [@Shindora](https://github.com/Shindora) (#156)

## 0.10.1

- **Fleet errors state the facts and suggest the fix.** A refused heartbeat or fleet admin call now
  says what the manager sees, not only what it refused: `address_change_refused` names the
  registered and the reported address and whether the server is drained or holds a node;
  `source_change_refused` and `approval_unbound` name the approved and the current source and the
  `QOD_FLEET_AUTO_APPROVE` list; `server_active` gives the server's liveness, node and last
  heartbeat. Each error ends with the commands that fix it and where to run them, on the manager
  or on the server. The error body gains optional `details`, `actions` (alternatives, each a
  `where`, a `command` and an optional `note`) and `retryable` fields, left out when unset, so
  every other error body is unchanged. The join token, passwords and SQL never appear in one.

- **Every `qod` command prints the manager's fix under an error,** as a `to fix:` block (`to fix
  (any one):` when there are alternatives); the admin UI shows the same block under a failed
  action.

- **`qod fleet join` stops on a misconfiguration no retry can fix.** Before its first successful
  heartbeat, an `https://` URL pointed at the manager's plain-HTTP REST port, a wrong join token, a
  URL with no fleet endpoint, or a name registered with another address now print the fix and exit
  with code 2 instead of retrying every 5 seconds forever. After a successful heartbeat it never
  exits on a refusal: it keeps its node running and retries. A failure that repeats prints one
  `still failing (<code>, N times), retrying` line instead of the full message each time, and a
  network failure leads with the explanation, the raw TLS or socket error last. The sample systemd
  unit gains `RestartSec=5` and `StartLimitIntervalSec=0`, so a join that exited is re-run.

- **Pending fleet slots and failed nodes explain themselves.** A pool waiting for a server carries
  `pendingDetail`, e.g. `3 servers: 1 pending approval (b), 1 drained (a), 1 busy (c): qod fleet
  approve b, or qod fleet undrain a, or join another server`, or the memory a slot needs against
  the largest free server; the UI shows it on the pending badge. `qod fleet join` recognises the
  common node start failures (port in use, DuckDB extension download blocked, catalog Postgres
  unreachable, duckdb missing) and reports a suggested fix, shown as `nodeAction` in `qod fleet
  servers` and the servers page. Liquibase `0046` adds the nullable `node_action` column to
  `qodstate_fleet_heartbeat`; it is applied at boot and safe under a rolling HA upgrade.

- **Fleet docs point `--manager` at the TLS proxy.** The examples used `https://<host>:20900`, the
  manager's own plain-HTTP port, which fails the TLS handshake. They now use the proxy URL
  (`https://mgr`); `http://<host>:20900 --insecure` stays the test-only form.

- **Manager modules must be recompiled against this core** (source-compatible, but the
  `ErrorResponse` constructor gained fields).

- **Release announcements on Discord are a digest.** The #news post lists each changelog entry's
  title and links to the full section at the release tag, in at most three messages, instead of
  the whole section: 0.10.0's 70 KB section hit Discord's rate limit partway and left a cut-off
  post. A rate-limited post is now waited out and retried.

## 0.10.0

- **Fixed: the metadata filter reads a system-catalog subquery inside parentheses.** A predicate
  such as `WHERE (x OR EXISTS (SELECT ... FROM information_schema.tables))` was denied ("a position
  this filter cannot rewrite"): jsqlparser 5 reads `(expr)` as a parenthesized expression list,
  which the filter's walk did not descend. It now filters the subquery like an unparenthesized one.
  Nothing leaked before: the filter's reference count denied the statement.

- **Fixed: the demo's federated source attaches on a default `run-jar.sh` launch.** The `acme_pg`
  source of `globex_tpcds` reads its connection from the manager's `QOD_PG_*` variables, which
  `run-jar.sh` and `run-jar.ps1` defaulted for their own Postgres probe without exporting, so a
  launch that did not set them logged "federation blob resolution failed" and the globex nodes
  booted without `acme_pg`. Both launchers now export host, port, user and password, defaults
  included; nodes still never inherit them. The demo source connects as the control-plane login:
  keep node lockdown on (`QOD_NODE_LOCKDOWN=true`) wherever the demo is reachable by others.

- **jsqlparser 5.4.162 and jsqltranspiler 1.16.** The SQL parser behind the ACL, column and row
  policies, the metadata filter and the write screens moves from 5.4.15, which changed under them:
  - A batch is now split where DuckDB splits it (at each `;` its lexer treats as a separator) and
    every statement is parsed on its own. The parser stopped returning a batch's first statement
    and stopped skipping a statement it cannot parse inside a batch, which would have denied any
    batch holding one (`USE mem.main; SELECT ...`) and let a `SHOW TABLES` after such a statement
    through the metadata filter unfiltered. Column and row policies still rewrite only a batch's
    first statement; the protected-write guard analyses every statement before them, as before.
  - `TABLE t` is read as a statement wherever it appears (`x = ANY (TABLE t)`, `IN (TABLE t)`,
    `EXISTS (TABLE t)`, `SELECT (TABLE t)`, `FROM (TABLE t)`). The ACL checks it as a read of `t`,
    and it is refused under a column policy (always in expression position, when `t` has one in
    table position) and under a row policy on `t`. Before, the ACL refused the statement form and
    the column policy rewrite missed `= ANY (TABLE t)`, which read every column of `t` unmasked.
  - Star modifiers are expanded from the parser's new transformer list: a column-list EXCLUDE /
    EXCEPT and REPLACE as before; RENAME, APPLY and a pattern EXCLUDE are refused under a column
    policy.
  - The write screen judges a statement that fails to parse on its original text too, not only on
    the parser's rendering of it.
  - jsqltranspiler 1.16 resolves `TRIM(x)` and a select-list `LIKE` again (1.14 and 1.15 threw on
    their absent optional parts, which denied them under column policies).

- **DuckDB 2.0.** Engine, nodes and JDBC move to DuckDB v2.0.0 (`org.duckdb:duckdb_jdbc:2.0.0.0`
  from Maven Central) and Quack protocol v3, with duckdb-quack at `f96420ed`, the commit the v2.0.0
  quack extension ships. All six libquackwire natives (linux-x86_64, linux-aarch64, osx-x86_64,
  osx-aarch64, windows-x86_64, windows-aarch64) are built against the release. DuckDB 2.x renamed its release assets: `run-jar.sh`,
  `run-jar.ps1`, the qod CLI and the images download `duckdb-cli-<platform>.tar.gz` and
  `duckdb-shared-libs-<platform>.tar.gz` (1.x shipped `.zip`s), so they need `tar` instead of
  `unzip`.
  BREAKING: the manager and every node upgrade together (restart every node). The native front
  door requires DuckDB 2.0 clients; a 1.x client gets "requires a DuckDB 2.0 client". It also
  admits a 2.0 client's `BEGIN TRANSACTION` and its INSERT data path (`scan_data_from_quack_client`,
  scoped to the client's own connection). DuckLake catalogs older than the latest version are
  migrated once by the manager's DuckLake initializer, under its advisory lock, to DuckLake 1.1
  (a catalog a 2.0 pre-release created at `1.1-dev1` included). Each migration is recorded in a
  `qod_meta.ducklake_migration` table in the catalog's database, and a current catalog attaches
  with no DDL, so a boot no longer re-runs the migration DDL (ACCESS EXCLUSIVE in Postgres)
  on every catalog. The initializer waits at most 5 s for a catalog table lock: when a long-running
  read holds one, it logs a WARN naming the database and retries on the next reconcile pass instead
  of stalling boot. Nodes, loaders and the demo seed attach as-is. The migration is one-way: back up catalog databases
  before upgrading, there is no downgrade.
  Upgrade, HA (`replicaCount > 1`): there is no rolling upgrade across this release. A manager on
  the previous version cannot reach a 2.0 node and a 2.0 manager cannot reach a 1.5.6 node, so
  during a rolling `helm upgrade` every statement routed across versions fails, and a 2.0 replica
  promoted to leader migrates catalogs that 1.5.6 nodes still serve. Back up the catalog databases,
  scale the manager to one replica and stop writers, upgrade it, restart every node once no
  previous-version replica is left, then scale back up.
  A DuckDB 2.0 client on the native front door gives up on a statement after its `http_timeout`
  (default 30 s); run `SET http_timeout = <seconds>` in the client session before a longer one
  (FlightSQL is unaffected). `VARIANT` columns reach FlightSQL clients as the Arrow
  `arrow.parquet.variant` extension type, a struct of two binary fields to a client that does not
  know it: cast to JSON for those clients.
  Fixed: native front door catalog sync on multi-node pools. A DuckDB client attaching a pool with
  more than one read-capable node could get an attached catalog with every schema and no table
  ("Table with name ... does not exist!"): its schema and table listings, joined on node-local
  oids, were routed to different nodes. A session's catalog reads now stay on one node. A FlightSQL
  Execute's soft pin to its Prepare node now also falls back to normal routing when that node is
  unhealthy, draining, quarantined or at its `maxConcurrent` cap.

- **Security: boot SQL can no longer run OS commands on the node host.** Database and pool
  `initSql`, and a `sql` federated source's `setupSql`, may no longer contain a line whose first
  non-blank character is `.`: the DuckDB CLI runs such a line from its `-init` channel as a
  dot-command, and `.shell` / `.system` ran an OS command as the node's OS user (the manager's user
  on the local backend, the join process's on a fleet server), so a tenant admin could reach the
  host and the control-plane secrets. Every write path (REST, CLI, MCP, manifest import) answers
  400. The manager also refuses to start a node whose resolved boot SQL holds one (this covers
  `{{secret.NAME}}` values spliced in at spawn and rows stored before this release, which now fail
  their spawn until fixed), and both spawn scripts refuse it too, so Kubernetes pods and fleet
  servers are covered.

- **Security: a MERGE `THEN DELETE` condition can no longer read past grants and policies.** The
  subquery in `WHEN MATCHED AND <cond> THEN DELETE` and `WHEN NOT MATCHED BY SOURCE AND <cond>
  THEN DELETE` was left out of the statement's table reads, so the QoD ACL, the OPA input and the
  column-mask / row-policy write guard never saw it: a tenant user who could write any table read
  a table they had no grant on, or the real values behind a mask or row filter (one value at a
  time through the deleted row count, or whole through an `error((SELECT ...))` message). That
  subquery is now checked like the `THEN UPDATE` / `THEN INSERT` forms, and an unrecognized MERGE
  action is refused. The earlier write-guard fix covered MERGE only in those two forms.
- **Security: one deeply nested statement can no longer crash the manager.** A statement nested
  deeply enough (`SELECT 1+1+...+1` with tens of thousands of terms, or hundreds of nested
  subqueries) overflowed the recursive SQL analysis and escaped as a `StackOverflowError`, which
  cats-effect treats as fatal: any authenticated user halted the whole manager, for every tenant.
  This reached the default configuration (routing reads the statement's tables even with the ACL
  off) as well as the ACL, OPA, lockdown, column-mask, row-policy write guard and filtered-metadata
  steps. Every analysis step now catches the overflow and refuses the statement fail-closed ("nested
  too deeply to analyse"); with the ACL off and no policy in play it is forwarded unanalysed, and the
  node answers it.
- **Security: a result column with no Arrow mapping no longer leaks manager memory.** A statement
  returning DuckDB's `TYPE` (`SELECT get_type(42)`, `make_type(...)`, `TRY_CAST(... AS TYPE)`, or
  a list, struct or map holding one) failed when the manager built its Arrow reader, and the node's
  imported result was never freed: every such statement leaked it for the life of the process, so
  any pool user, even one with no table grants, could grow the shared manager until it was
  OOM-killed. FlightSQL queries and schema probes, MCP and REST previews were all affected; the
  native front door was not. The result is now freed, and the statement fails with "a result column
  of type TYPE has no Arrow mapping and cannot be returned; cast it to VARCHAR".
- **Security: a masked column can no longer be read raw by shadowing or aliasing its qualifier.**
  DuckDB binds `q.name` to the innermost binding `q` only when it has the column; otherwise it reads
  column `q` and takes its field `name`, and failing that climbs to the enclosing query. A holder
  of a column mask or deny policy read the protected values raw both ways: a correlated shadow
  (`SELECT (SELECT x.c_email FROM (SELECT 1 AS a) x) FROM customer x`, the inner `x` a derived
  table, CTE, VALUES or base table lacking the column) and a struct field through an alias named
  like the masked column (`SELECT c_addr.city FROM customer AS c_addr`, also three-part, method
  call, WHERE and ORDER BY forms, and `SELECT *` over a DuckLake table with that alias). Both
  forms, in every clause and both unresolved-table modes, are now refused. A qualifier that names
  a covered column is refused even where DuckDB would bind it to the table (`SELECT c_addr.c_id
  FROM customer AS c_addr`): alias the table differently.
- **Fixed: a FlightSQL `executeUpdate` whose COMMIT fails is no longer acknowledged.** On a
  DuckLake pool a write runs inside a stamped transaction whose COMMIT is deferred until its result
  is read. The DoPut path (JDBC `executeUpdate`, and the prepared-update calls of Arrow JDBC, ADBC
  and DBeaver) read only the row count, closed the result and then acknowledged it, so a COMMIT
  that failed there (a DuckLake write-write conflict with a concurrent writer, a node stopped right
  after the statement, a lapsed lease) was logged at WARN and swallowed: the client got its row
  count for a write the node had rolled back. The result is now read to the end, committing,
  before the count is acknowledged; a conflict fails the update with a retryable UNAVAILABLE ("retry
  the statement"), any other COMMIT failure with INTERNAL, as DoGet already did. A COMMIT failure
  on a stream nobody reads to the end is now logged at ERROR. Statement history and the write audit
  still record such a statement as `ok`.
- **Fixed: a FlightSQL batch led by a read no longer runs twice.** To answer a Prepare,
  GetFlightInfo or GetSchema with a result schema, the edge ran the statement on a node; for a
  batch (`SELECT 1; INSERT INTO orders VALUES (1)`, `SET VARIABLE v = 1; INSERT ...`, any lead
  but a write) and for a single `USE`, `SET`, `CALL` and other non-query statements it ran the
  whole text, so the write committed at prepare time with no history row or audit, and the Execute
  ran it again: every such row was written twice (one ADBC `cursor.execute` or `qod sql "..."` is a
  Prepare plus an Execute), and a lone GetSchema wrote with no trace at all. A batch, and every
  non-query statement but a lone `PRAGMA`, now reaches a node only when executed, once; its result
  schema is advertised as absent and read from the result stream, which the ADBC driver accepts. A
  client that reads the schema before executing (an ODBC driver behind Power BI) gets none for
  these statements.
- **Security: a batch led by a read can no longer launder a masked or filtered table.** A
  statement is classified by its first statement only, so `SELECT 1; INSERT INTO scratch SELECT
  c_email FROM customer` counted as a read: the protected-write guard let it through, the column
  and row rewriters (which parse only the first statement) left it unchanged, and the node ran the
  INSERT, copying the raw masked values or unfiltered rows into a table the holder of a column or
  row policy could read back. A batch of more than one statement from such a principal now has
  every statement analysed, whatever leads it: a write reading a protected table is refused as a
  single one is, and so is a plain read of a protected table after the first statement ("cannot be
  read in a multi-statement batch; send that query on its own"), which the rewriters never saw.
- **Security: a CTE shadowing a table can no longer launder a masked column through an INSERT.**
  In `WITH leak AS (SELECT c_email FROM customer) INSERT INTO leak SELECT * FROM leak` the
  protected-write guard checked the INSERT's SELECT without its leading WITH, so `leak` resolved to
  the physical, unpoliced table and the statement was allowed, while DuckDB read the CTE and wrote
  the raw masked (or `deny`-policied) values into `leak` for the policy holder to read back. The
  guard now checks the SELECT together with the statement-level WITH, so that INSERT is refused
  like `INSERT INTO leak SELECT c_email FROM customer`; a CTE reading only unmasked columns is still
  allowed. An INSERT carrying a WITH both before `INSERT` and inside its SELECT is refused when it
  reads a masked table.
- **Security: BREAKING: column masks and row filters hold for `<catalog alias>.table` with the ACL
  off.** DuckDB reads `acme_tpch.customer` as catalog `acme_tpch`, current schema, so it is the same
  table as a bare `customer`, but the mask and row-filter checks read `acme_tpch` as a schema and
  matched no policy. With `QOD_ACL_ENABLED=false` (the default outside `qod serve`), a user holding
  a column or row policy could copy the raw masked values or the filtered-out rows into a table of
  their own (`CREATE TABLE mine AS SELECT c_email FROM acme_tpch.customer`), and a user holding a
  row policy could read every row with a plain `SELECT * FROM acme_tpch.customer`. The same held for
  a federated alias (`pg_src.customer`). For a user holding a column or row policy, a two-part name
  whose first part is a catalog attached on the pool is now refused whatever the ACL setting, as the
  ACL already refuses it when on: "ambiguous two-part name 'acme_tpch.customer': 'acme_tpch' is an
  attached catalog; qualify fully as 'acme_tpch.<schema>.<table>'". Users without a policy are not
  affected; a user with one writes `customer`, `main.customer` or `acme_tpch.main.customer`.
- **Security: row filters hold for PIVOT sources and EXPLAIN.** The row-policy rewrite wraps a
  table in the positions it knows (FROM, JOIN, FROM-first, a parenthesized TABLE statement) and
  passed everything else through unchanged, so `SELECT * FROM (PIVOT customer ON ...)`, in any
  position (a CTE body, a scalar, EXISTS or IN subquery, beside a filtered read of the same table),
  pivoted every row, and `EXPLAIN ANALYZE SELECT ... FROM customer` ran its query unfiltered,
  leaking hidden rows through row counts and error messages. A row policy holder's statement is now
  refused when a table their policy covers is read anywhere the filter cannot reach ("pivot a
  subquery instead: PIVOT (SELECT * FROM t) ..."), and an EXPLAIN of a statement reading such a
  table is refused. A pivoted subquery is filtered as before.
- **Security: node lockdown judges EXPORT DATABASE like COPY ... TO.** EXPORT DATABASE writes
  `schema.sql`, `load.sql` and one file per table to its target directory, but no lockdown rule
  looked at it: with the ACL off, a tenant user on a locked-down pool could write to the node's
  local disk (on a pool with a local data path) or into the denied DuckLake data bucket, both of
  which `COPY ... TO` is refused. Its target is now judged as a COPY path is: a local path or a
  denied bucket is refused, another object-store URL is admitted.
- **Security: a PREPARE named by a string no longer hides the statement it prepares.** DuckDB
  takes a string as a prepared statement's name (`PREPARE 'p' AS ...`, and `E'p'`, `$$p$$`,
  `$t$p$t$`), but the screens skipped a `PREPARE <name> AS` head only for an identifier name, so
  they judged the word `PREPARE` and admitted `PREPARE 'p' AS COPY (...) TO '/tmp/x.csv'; EXECUTE
  p`: a node-local file write and a write into the denied DuckLake bucket under lockdown, and,
  with the ACL on, a COPY to any path or URL for a tenant user holding the wildcard ALL grant. The
  prepared statement is now judged whatever the name's form.
- **Fix: maintenance no longer deletes files a live branch still reads.** A branch reads its
  parent's Parquet files by absolute path. The parent's merge step folds small files into one,
  deleting their catalog rows and scheduling them for cleanup, and a later cleanup deleted them:
  the branch could no longer scan its pre-fork data, and its unmerged work could no longer be
  merged. The pinned-file check meant to prevent this could never match. While a database has a
  live (open or proposed) branch, maintenance now skips the merge and cleanup steps and records the
  run `partial`, saying why; they resume once the branch is merged, discarded or expired. The
  pinned-file check is removed, and a run's `filesCleaned` now counts the files cleanup actually
  deleted rather than every file scheduled for deletion (files inside the grace window stay
  scheduled and used to be counted too). A DuckLake `CHECKPOINT` run by a superuser still merges
  and cleans up on its own.

- **Security: BREAKING: CHECKPOINT and DuckLake maintenance are reserved to superusers.** Every
  CHECKPOINT form (`CHECKPOINT`, `CHECKPOINT <catalog>`, `CALL checkpoint(...)`, `FROM
  checkpoint(...)`, behind `EXPLAIN` / `PREPARE`) and the destructive DuckLake maintenance and
  retention calls (`ducklake_merge_adjacent_files`, `ducklake_rewrite_data_files`,
  `ducklake_flush_inlined_data`, `ducklake_expire_snapshots`, `ducklake_cleanup_old_files`,
  `ducklake_delete_orphaned_files`, `ducklake_set_option`, and the bare or catalog-qualified
  `merge_adjacent_files()` / `set_option(...)` macros) are refused to tenant principals in every ACL
  mode, and to every caller under lockdown, like `FORCE CHECKPOINT`. Before, a tenant user could run
  DuckLake's whole maintenance chain (the default `qod_all_tables` role covered it, and with the ACL
  off nothing checked it) and delete parent files a live branch or time travel still reads. QoD's
  own maintenance and branch merges do not go through the edge and are unaffected. DuckLake's other
  per-schema macros (`snapshots`, `table_info`, `table_changes`, `table_insertions`,
  `table_deletions`, `current_snapshot`, `last_committed_snapshot`, `options`, `settings`,
  `set_commit_message`) are now gated like the `ducklake_*` family whenever the ACL validates.
  CHECKPOINT classifies as DDL (it joins the default `QOD_CLASSIFIER_DDL` list), so a superuser's
  reaches a writer and is stamped and audited.

- **Security: `histogram()` / `histogram_values()` with a computed source no longer reach the
  DuckLake metadata catalog.** These table macros run `query_table(source)`, so a source built at
  run time (`'__duck' || 'lake_metadata_<alias>.ducklake_data_file'`) passed the metadata-catalog
  screen in the default ACL-off posture and returned the per-file encryption keys. A non-constant
  source in a table position is now refused to non-superusers, and a constant one is screened for
  the metadata prefix; the `histogram(col)` aggregate is unaffected.

- **Security: a backtick-quoted table or column no longer defeats column masks and row filters.**
  On DuckDB 2.0 a backtick quotes an identifier, and the access checks read it as one, but the
  policy rewriters only unquoted double quotes: `` FROM `orders` `` skipped the row filter and
  `` upper(`email`) `` read a masked column raw (and a CTAS laundered it into another table). One
  shared unquote now serves every policy site, and the edge renders backtick identifiers as double
  quoted before the checks. A double-quoted masked column inside an expression (`upper("email")`) is
  now masked instead of refused.

- **Security: the spawn script's stale-directory sweep no longer trusts shared `/tmp`.** It now
  considers only real directories owned by the current user, never follows a symlink (nor chmods
  through a symlinked `secrets`), deletes a recorded spill directory only when it is a `qod-node.*`
  directory directly under the host's spill root, treats another user's live process as alive, and
  can no longer abort a spawn. Before, any local user sharing `/tmp` with a bare-host manager or
  fleet server could make the next node spawn `rm -rf` an arbitrary path and block every later
  spawn. The PowerShell twin gets the same hardening.

- **Security (Helm chart): node lockdown is on by default, and `postgres.user` has no default.**
  With the chart's former defaults (SQL ACL off, lockdown off, `postgres.user: postgres`), any
  tenant user could `read_text` the node's mounted `/var/run/qod-secrets/pgPassword`. For a database
  created without its own metastore credentials that is the control plane's Postgres superuser
  password, which opens the control-plane database (every tenant's password hashes, tokens and
  catalog passwords), every other tenant's catalog (including per-file encryption keys) and the
  server itself (`COPY ... TO PROGRAM`). New `security.nodeLockdown` (default `true`, renders
  `QOD_NODE_LOCKDOWN`) and `security.aclEnabled` (default `false`, renders `QOD_ACL_ENABLED`)
  values; `helm install` prints a warning when both are off. Lockdown refuses ATTACH, INSTALL, LOAD,
  protected settings and local file reads to non-superusers; a pool can still opt out with
  `POST /api/pool/setLockdown`, and its tenant users can then read the file again unless the ACL is
  on. Superusers are never screened. BREAKING for chart users: `postgres.user` must now be set; use
  a dedicated non-superuser role with `CREATEDB` that owns the control-plane database (`CREATE ROLE
  qod LOGIN CREATEDB PASSWORD '...'; CREATE DATABASE qod OWNER qod;`), and tenant statements that
  relied on ATTACH, INSTALL, LOAD or local file reads are refused until their pool opts out. This
  does not bound what the credential reaches once read (a superuser, or a pool that opts out, still
  gets the shared login); one Postgres role per catalog database is designed but not implemented.
  The manager's own defaults (`qod start`, `run-jar.sh`, Docker) are unchanged.

- **Fixed: `qod serve --demo`, and `qod start` / `qod serve` with macOS `/usr/bin/java` or on
  Windows, refused to boot ("native Quack client cannot run on this host").** The launcher never
  told the manager where its libduckdb was: the demo did not provision libduckdb at all, SIP strips
  `DYLD_LIBRARY_PATH` from `/usr/bin/java`, and on Windows the lib directory never reached `PATH`.
  Every launcher path now provisions libduckdb and exports `DUCKDB_CACHE_DIR`, so the manager
  preloads it by absolute path; on Windows the lib directory is also put on `PATH`. When libduckdb
  was found but the native still fails, the boot error says provisioning worked, and its hint names
  the qod CLI cache and `DUCKDB_CACHE_DIR`.

- **Fixed: an upgraded qod CLI kept running the DuckDB it cached for an earlier release.** The
  manager refused to boot, nodes spoke Quack v1, and `qod fleet join` reported the pin rather than
  the engine it ran. The CLI cache is now versioned, `<user cache>/qod/duckdb/<version>/{bin,lib}`
  (the same layout as `DUCKDB_CACHE_DIR`), and `DUCKDB_VERSION` is honoured. Existing qod caches
  are re-downloaded into the versioned layout on first run; the old unversioned `duckdb/bin` and
  `duckdb/lib` directories are no longer read and can be deleted. `qod fleet join` reports the
  version the duckdb binary itself prints.

- **Fixed: `scripts/stop-jar.sh` exited 1 silently, before stopping anything,** when no unmarked
  `spawn-quack-node.sh` wrapper was running (always the case with this release's own wrappers), so
  a manual stop left the manager and its nodes running and `run-jar.sh NUKE=1` wiped state under a
  live manager.

- **Stopping a local manager stops only its own nodes.** BREAKING for anyone scripting
  `scripts/kill-quack-nodes.sh` as a host-wide reset: `stop-jar.sh`, `stop-jar.ps1`, `qod stop` and
  `kill-quack-nodes.sh` now stop only the nodes of the manager on their `QOD_ON_DEMAND_PORT`,
  recognized by the marker `<rest-port>-<boot id>` the manager passes as the spawn script's second
  argument, so another manager's nodes on the same host (an isolated test stack) are left alone. The
  old host-wide reset is `kill-quack-nodes.sh --all`. Upgrading with orphan nodes left by an earlier
  release: their wrappers carry the node token where the marker now goes, so neither the default
  mode nor `--unmarked` matches them and `stop-jar.sh` / `qod stop` do not report them; use
  `kill-quack-nodes.sh --all` (with no manager running). The spawn scripts take
  `<port> [<manager-marker>]`.

- **Typed Postgres and MySQL federated sources.** New source types `postgres` and `mysql` attach an
  external database from typed fields (host, port, database, user, password, plus `sslMode`, and
  `schema` for Postgres), with no SQL to write: REST `connection` on the federated-source create,
  `qod federation create --type postgres|mysql` (`--host`, `--port`, `--database`, `--user`,
  `--schema`, `--ssl-mode`, `--connection`), the MCP `upsert_federated_source` tool, manifests and
  the admin UI. The password is always a source secret (inline or `externalRef`) named by a
  `{{secret.NAME}}` placeholder and is required; the CLI's `--password-stdin` / `--password-prompt`
  and the UI's write-only password field store it for you. The rendered SQL carries the connection
  on a temporary DuckDB secret and attaches with no credential in the ATTACH path (only
  `connect_timeout=10` for Postgres), so the password never shows in `duckdb_databases().path` or
  connection errors, then drops the secret right after the ATTACH so no session can reuse the
  credentials once the ATTACH returns (a re-attach without `READ_ONLY` would otherwise write through
  them); the attached catalog keeps working and reconnects without it. New sources default to
  read-only, enforced by the engine (`READ_ONLY`) and the edge. The SQL ACL and node lockdown are
  both off by default, so while a pool has a read-only catalog (any source type) the edge refuses,
  for every caller, superusers included: `postgres_execute`, `postgres_query`, `mysql_execute` and
  `mysql_query` targeting a read-only catalog or a catalog it cannot read from a string literal;
  `query` / `query_table` with a computed argument; and `json_execute_serialized_sql`. Through them
  a session could end the remote's read-only transaction and write. Calls to writable catalogs and
  constant `query('...')` bodies (judged by the same rule) are unchanged. This screen reads the SQL
  text only: a table macro or view that already wraps a passthrough, created before the catalog
  became read-only (a DuckLake catalog keeps such a macro), and macros or views in attached
  databases are not seen. A database user without write privileges on the remote is the complete
  guarantee; configure one. The attach verifier now watches these
  sources like Iceberg ones (`attachStatus`, per-node failures, retry) and drops the secret when a
  retried attach fails. Manifest import applies the same validation as REST and MCP to every typed
  source (Iceberg included). Fixed with it: a secret value containing `{{` no longer fails the
  tenant-db's whole federation setup (the placeholder check now runs before substitution). A `sql`
  source's setupSql may not mention the reserved secret prefixes `qod_pg_`, `qod_mysql_`,
  `qod_ice_` (judged on the text with `{{alias}}` expanded: it prevents an accidental collision
  with a typed source's secret, not a name spliced in through a `{{secret.NAME}}` value). MySQL is implemented and unit tested but not verified live (the DuckDB 2.0 toolchain
  has no mysql extension), including whether `READ_ONLY` alone refuses writes through it.

- **Security: nodes and the manager no longer load the OS user's persistent DuckDB secrets.**
  DuckDB loads every secret stored under `~/.duckdb/stored_secrets` into an instance on first
  secret use, so a developer's or operator's own cloud keys reached every node (any tenant query
  could use them) and the manager's in-process DuckDB. Every node now points `secret_directory`
  below a read-only marker file in a read-only, private directory of its own (`secrets` in the
  node's working directory: 0500 around a 0400 file; an owner-only ACL denying file creation on
  Windows), before any secret or ATTACH, then puts the secret manager in use so no session can move
  it back. The path can never exist as a directory, so no persistent secret loads and
  `CREATE PERSISTENT SECRET` on a node fails ("File exists"), for root too: use a temporary secret,
  or the database's `objectStore`. If either setup statement fails the node does not start. The
  manager's in-process instances use one such path per JVM, and the `qod serve` demo seeder's DuckDB
  uses it too (and no longer runs `~/.duckdbrc`). Persistent secrets themselves stay enabled, so a
  postgres or DuckLake ATTACH with inline credentials (for example in federation SQL) keeps working;
  turning them off instead would have made DuckDB 2.0 refuse every such ATTACH ("Unknown secret
  storage found").

- **Security: node init SQL no longer lands in `shell_history()`.** On DuckDB 2.0 the CLI records
  every statement it reads from stdin, and the spawn scripts fed the node's whole init SQL that way,
  so `SELECT * FROM shell_history()` on a node returned it: the node token, the catalog Postgres
  password, and the object-store and federation credentials. The init SQL now reaches duckdb through
  `-init` (a FIFO on Linux and macOS; on Windows a current-user-only secrets file that DuckDB itself
  deletes the instant it has read it, named from a no-secrets outer init file), which the CLI does
  not record. The node's stdin is the null device, so no statement or dot-command can be injected on
  the node's own connection. The `-init` channel itself still interprets dot-commands, which is why
  boot SQL is screened for them (see the init SQL entry below). The node is kept alive by a `.shell` dot-command that waits for the
  wrapper process to exit, not by a query: a query pinned a DuckDB transaction (blocking CHECKPOINT
  on a duckdb-file node and holding a catalog Postgres session idle-in-transaction on a DuckLake
  node) and on 2.0 could spin a CPU core for the node's life. The wait also means a node no longer
  outlives a forced kill of its wrapper, best effort: it polls the wrapper's pid, so if the OS hands
  that pid to another process before the next poll, the node lives until that process exits. A crash before the Windows secrets file is read leaves it
  only until a later spawn's sweep, and the wrapper stops a node that fails to delete it. On Windows
  the CLI is only ever handed paths relative to the node's working directory, in ASCII, so a temp
  directory under a profile with an accented or other non-ASCII name (or a quote) works. A failing init statement still does not stop the node. `-init`
  also means a node no longer runs the OS user's
  `~/.duckdbrc`. The CLI only keeps this history in memory when stdin is not a terminal (nothing was
  written to `~/.duckdb_history`), and 1.x CLIs have no `shell_history()`. If you ran DuckDB 2.0
  nodes before this release, rotate what they could read: the catalog Postgres passwords, the
  object-store keys and the federated-source credentials.

- **Nodes run in an empty private working directory.** DuckDB 2.0 reads a file named by an
  unquoted dotted table name when no such schema exists (`SELECT * FROM x.csv` read `./x.csv` from
  the manager's own working directory). Every node, on every runtime (local, Windows, fleet,
  Kubernetes), now starts duckdb in a fresh, empty, per-node directory private to its user, removed
  when the node stops. A relative local dataPath (the bundled `./ducklake/tpch` default is one) is
  resolved against the directory the node used to run in and attached with `OVERRIDE_DATA_PATH`,
  since DuckLake recorded the relative spelling; the override applies to that attach only. Each
  node now spills to its own `temp_directory` (a per-node directory under `/duckdb-tmp` on
  Kubernetes, under `.tmp` of the starting directory elsewhere) instead of a `.tmp` shared by every
  node of the host. An operator's `SET temp_directory` in the database or pool init SQL still wins.
  Branches of a database with a relative dataPath now record the parent's files by absolute path,
  and the merge node attaches the branch by its absolute path. BREAKING: a relative path in an
  operator's database or pool `initSql` or federation SQL (for example `CREATE VIEW ... FROM
  'data/x.parquet'` or `ATTACH 'x.duckdb'`) no longer resolves against the manager's directory,
  because the node no longer runs there; use an absolute path or an object-store URL. Every spawn
  also creates the per-node spill directory under `.tmp/` in the manager's (or `qod start` user's)
  working directory up front, where duckdb previously created `.tmp` only on first spill.
  Upgrading: a branch cloned before this release from a relative-dataPath database cannot read the
  parent's files any more; discard and recreate it.

- **Native client lease.** The manager-to-node native client heartbeats each node connection
  under a lease: `QOD_QUACK_NODE_LEASE_SEC` (default 30, a heartbeat every third, floor 1 s).
  Node connections are released on error and on cancel. New `QOD_DUCKDB_EXTENSION_DIR` points the
  manager's DuckDB at a local extension directory and turns on unsigned extensions.

- **Fixed: the manager leaked 40 bytes per node response.** Every decoded PREPARE and FETCH
  response left its Arrow stream struct allocated in the native client (about 4 GB a day at 1000
  statements per second, plus two per healthy node every health-check interval). The struct is
  freed once Arrow has taken its contents.

- **Fixed: a DuckDB pre-release passed for the release.** `run-jar.sh` and `run-jar.ps1` accepted
  any cached CLI whose version merely contained the pin (`v2.0.0-alpha46057` for `2.0.0`); they
  now require the exact version and reinstall otherwise.

- **The native client is the only manager-to-node client.** BREAKING: the embedded fallback client
  (an in-process DuckDB running `quack_query` over JDBC, behind a JVM-wide mutex) is gone, since
  the DuckDB 2.0 JDBC disables the Arrow export it needed. `QOD_NATIVE_CLIENT` and
  `QOD_NODE_DISABLE_SSL` (which only the fallback read) are removed and ignored if still set, and
  so is the Helm value `quackNode.tls.enabled`. Windows on ARM64, which only ran on that fallback,
  gets its own native (`windows-aarch64/quackwire.dll`, built on GitHub's Windows ARM runner): run
  it with an ARM64 JVM, which `qod start` downloads, and `run-jar.ps1` fetches the windows-arm64
  DuckDB whenever the JVM's `os.arch` is aarch64. A manager whose platform has no bundled
  libquackwire, or whose native cannot load (for instance libduckdb not found), refuses to boot with a message naming the platform, the expected
  `libquackwire/binaries/<platform>/` binary and `DUCKDB_CACHE_DIR`, instead of falling back. The
  demo no longer pins the fallback either.
  Every native now carries a build marker (Quack protocol, DuckDB version and source id,
  duckdb-quack commit). The manager refuses to boot with a "stale libquackwire native" message when
  the marker disagrees with `/native/VERSION` or with the loaded libduckdb, or when the native
  predates markers, instead of booting on a stamp that vouches for a stale binary (on Linux such a
  native used to boot and then kill the JVM with "symbol lookup error" at the first node contact).
  Linux natives link with `-z now`, so a missing symbol fails at load. `verify_quackwire_binaries`
  and `refresh-quackwire-binaries.sh` check every binary's marker, and the refresh takes the
  `quackwire.yml` run of the commit being released (or `QUACKWIRE_CI_RUN=<id>`) instead of the
  latest green run on main. A new `release pins` check, also run before every snapshot and release
  publish (node and worker images included), refuses a pre-release DuckDB JDBC or a `mavenLocal`
  resolver on main.

- **Security: DuckDB 2.0 hardening.**
  - Data-modifying CTEs classify as writes and fail closed in the ACL.
  - Four-part (nested schema) names fail closed.
  - Executing EXPLAIN forms (ANALYZE / ANALYSE, option lists) classify as the explained statement.
  - Lockdown denies `CONNECT` / `DISCONNECT` and extension repository DDL, protects
    `allow_extension_repositories`, `extension_directories` and the other settings that move
    extension, secret or file locations, or redirect the node's outbound connections, and judges
    path-shaped quoted identifiers. It also denies the `enable_logging()` call and protects the
    logging settings (`enable_logging`, `logging_level`, `logging_storage`, `logging_mode`,
    `enabled_log_types`, `disabled_log_types`, `pg_debug_show_queries`), denies the functions that
    run raw SQL on or open a connection to another database (`postgres_query` / `postgres_execute`,
    `postgres_scan` / `postgres_scan_pushdown` / `postgres_attach` / `postgres_configure_pool`, the
    `mysql_*` and `sqlite_*` equivalents) and `getenv` (reads the node's environment, including the
    catalog password), and judges the statement an `EXPLAIN ANALYZE` or a `PREPARE ... AS ...; EXECUTE`
    carries, which DuckDB 2.0 executes.
  - BREAKING: settings that change how a node parses SQL (`dialect_compatibility_mode`,
    `current_dialect`, `active_grammar_extensions`, `allow_parser_override_extension`,
    `preserve_identifier_case`, `show_behavior`, `table_function_identifier_conversion`) and
    `redact_http_logs` / `allow_unredacted_secrets` are refused for every caller, superusers
    included, whatever the ACL mode and the lockdown flag: most are GLOBAL, so one session would
    change how every session on the node is parsed, or expose the node's credentials in its logs.
  - BREAKING: `IMPORT DATABASE` (and its `PRAGMA import_database(...)` form) is refused for every
    caller, superusers included: it replays SQL files the gateway never reads.
  - `postgres_query` / `postgres_execute` and the other raw-SQL / arbitrary-connection functions
    and `getenv` are denied to tenant-scoped principals whenever the ACL validates (QoD-grant and
    OPA modes), the same class as `query()` / `query_table()`. A superuser keeps the raw federation
    passthrough; with the ACL off and lockdown off nothing is blocked, like any other statement.
  - Trigger DDL is reserved to superusers and own-tenant admins ("CREATE TRIGGER is restricted to
    tenant administrators").
  - The edge's comment stripper, statement splitter and classifier share one lexer ported from
    DuckDB 2.0's tokenizer (dollar and E-strings, backtick identifiers, unicode spaces), and
    function calls are detected from its tokens (backtick and double-quoted names).
  - The edge screens lex the SQL before folding case (dollar-quote tags are case-sensitive in
    DuckDB), and the catalog write screen classifies the original statement text.
  - BREAKING: the DuckLake metadata catalog (`__ducklake_metadata_<alias>`, whose
    `ducklake_data_file` / `ducklake_delete_file` hold every per-file encryption key of an
    encrypted database) and the key-returning DuckLake functions (`ducklake_list_files`,
    `ducklake_commit`) are refused to every caller who is not a superuser, whatever the ACL mode
    (QoD grants, OPA, ACL off) and the grants (the built-in `qod_all_tables` `*.*.* ALL` no longer
    reaches them), and to every caller on a pool under lockdown. Any quoting, `USE`,
    `SET search_path`, string arguments and `query()` bodies are covered, and any string literal
    or comment that mentions the name is refused too (an over-deny, the safe direction); a
    run-time-computed target (`query_table('__duck' || 'lake...')`, a `search_path` / `schema`
    set to an expression in any `SET` / `PRAGMA` form, the `postgres_query` / `query` family with a
    non-constant argument) is refused for the same callers. The string-named table carriers
    (`query_table('<name>')`, `query('<sql>')`, `duckdb_table_sample('<table>')`) have their
    literal screened for the metadata catalog and are refused with any non-literal argument.
    `json_execute_serialized_sql` (table function and pragma) is refused outright to the same
    callers: a serialized plan names its catalogs in JSON strings DuckDB decodes after the screen
    reads them. The data tables themselves and the other DuckLake functions are unchanged.
    The screen knows the metadata catalog by its name: a caller who holds the catalog's Postgres
    password and may ATTACH (a tenant user with the ACL off and lockdown off) can attach that
    database again under another alias and read the keys there, so this guarantee also rests on
    that password staying secret.
    String literals are read as DuckDB reads them: a literal continued on the next line
    (`'__duck'` newline `'lake_metadata_x'`, which DuckDB folds into one value) is judged folded,
    in every carrier, `query()` body and `SET` / `PRAGMA` form.
  - Lockdown judges a `COPY` path as DuckDB reads it: a path continued on the next line, an
    escape string or a dollar-quoted string is folded and decoded before the remote and
    denied-bucket checks (a continued path could name a denied bucket, and the other two forms
    were not judged by the COPY rule).
  - `duckdb_table_sample` (new in 2.0; reads the table its string names) and the Iceberg catalog
    functions that act on a table or schema named by a string outside every table grant
    (`iceberg_rewrite_data_files`, `iceberg_rollback_to_snapshot`, `iceberg_to_ducklake`,
    `iceberg_table_properties` / `iceberg_schema_properties` and their `set_` / `remove_` forms) join
    `query_table` in the tenant-ACL class: refused to tenant-scoped principals under QoD grants and
    OPA, never covered by the `*.*.* ALL` wildcard.
  - BREAKING for non-superusers who set these: node-wide settings are reserved to superusers,
    whatever the ACL mode and the grants, and refused to every caller on a pool under lockdown:
    in any `SET` / `RESET` / `PRAGMA` form (glued quotes, behind `EXPLAIN` / `PREPARE`), threads
    (`threads`, `worker_threads`, `external_threads`, `async_threads`), memory and temp space
    (`memory_limit`, `max_memory`, `max_temp_directory_size`, `temp_directory`), the allocator,
    checkpoint / WAL / storage knobs, the shared HTTP client and Postgres pool, logging and
    profiling, extension loading, and every `quack_*` (server limits, `quack_debug_*`), `debug_*`
    and `verify_*` setting; any `SET GLOBAL` / `RESET GLOBAL`; `FORCE CHECKPOINT`; and the
    node-control calls `quack_serve`, `quack_stop`, `quack_cancel`, `quack_identify`,
    `quack_clear_cache`, `pg_clear_cache`, `enable_logging` / `disable_logging`,
    `truncate_duckdb_logs`, `enable_profiling` / `disable_profiling`, `force_checkpoint`. One
    session changing them starved or slowed every session of the pool. Operators set them at node
    start (database / pool `initSql`, `qod pool set-resources`). Session settings a client sends
    (`search_path`, `schema`, `TimeZone`, `Calendar`, `http_timeout`, `enable_progress_bar`,
    `errors_as_json`, `max_execution_time`, `s3_*`, `SET VARIABLE`, ...) are unchanged.
    BREAKING: on DuckDB 2.0 a `SET` / `RESET` / `PRAGMA x = v` without a scope writes a
    GLOBAL-default setting node-wide, exactly like `SET GLOBAL`, so for non-superusers (and every
    caller under lockdown) a bare `SET` of such a setting (`default_order`, `null_order`,
    `default_collation`, `preserve_insertion_order`, `enable_optimizer`,
    `immediate_transaction_mode`, `extra_http_headers`, `ducklake_*`, `pg_staleness_query*`,
    `iceberg_use_metadata_log`, ...) is refused: use `SET SESSION <name>` / `RESET SESSION <name>`.
    Aliases are judged as the setting they name (`force_mbedtls_unsafe` is
    `debug_force_mbedtls_unsafe`), and a setting name the gateway does not know is refused (fail
    closed). The scopes come from the engine source (`scripts/dev/gen-duckdb-setting-scopes.py`,
    regenerated at every pin bump). The `mysql_pool_*` and `mysql_debug_show_queries` settings and
    `mysql_clear_cache()` join the node-wide set. The list is shared with lockdown's protected
    settings (one source).
  - No secret reaches a node process's environment or command line, on any backend: a node user
    with SQL could read `getenv()` or `/proc/<pid>/environ` of duckdb and of its wrapper script.
    The catalog password, the encryption key, the federation and object-store SQL, the node token
    and the object-store credentials now reach the spawn script as files of a private directory
    (`QOD_SECRETS_DIR`, 0700 / 0600, owner-only ACL on Windows) that the script deletes right after
    reading (local and `qod fleet join`), or of a read-only Secret volume (mode 0400) on
    Kubernetes, replacing every `secretKeyRef` env var. Local nodes no longer inherit the manager's
    own credentials (`QOD_API_KEY`, the session JWT secret, passwords). BREAKING for custom node
    images and launchers: the spawn script takes `<port> [<manager-marker>]` (no token argument;
    the token is a file in `QOD_SECRETS_DIR`), ignores secrets passed as env vars,
    and the node image entrypoint no longer reads `QOD_NODE_TOKEN`; restart every K8s node after
    upgrading. On Kubernetes the mounted files stay readable by a node user with unrestricted SQL
    (superuser, or ACL off without lockdown). For a database without its own metastore credentials
    that file holds the control plane's own Postgres login, which opens the control-plane database
    and every tenant's catalog (and the server itself when it is a Postgres superuser); the Helm
    chart now turns lockdown on by default (see the chart entry above).
  - The DuckLake catalog's Postgres password no longer rides an ATTACH string, where
    `SELECT path FROM duckdb_databases()` (and connection errors) showed it to any SQL user of the
    node, who could then reach the catalog and its encryption keys under a name of their own. Nodes
    (both spawn scripts), the merge node's branch attach, the manager's DuckLake initializer, the
    demo seed, the TPC-H / TPC-DS / SSB loaders and the demo federation source put it in a
    temporary `TYPE postgres` secret that the ATTACH names (`SECRET` / DuckLake
    `METADATA_PARAMETERS`) and drop the secret right after attaching, so no session can reuse it.
    Restart every node to pick it up. Federation sources you wrote yourself keep whatever their
    `setupSql` says: use the same pattern for a Postgres or MySQL source.
  - The ACL parser (and the protected-write guard, the metadata filter and the CLS / RLS
    rewriters) reads lexer-canonical SQL: escape strings, dollar-quoted strings, `//` and a word
    glued to a literal could hide a subquery from the ACL while DuckDB read the table. A rewrite
    that cannot be shipped as the caller's statement (it holds `//` or a time-travel clause) is
    refused instead.
  - Time-travel clauses are found on lexer tokens: a clause shape inside a string literal or a
    comment no longer deletes real SQL before the ACL parse.
  - Four-part names also fail closed on `QOD_ACL_DIALECT=generic`.
  - Lockdown denies `query()` / `query_table()` / `json_execute_serialized_sql()` for every caller,
    judges replacement-scan literals at every depth (subqueries, JOIN, comma joins, parenthesized
    table positions), and covers the avro and iceberg readers (`read_avro`, `avro_metadata`,
    `iceberg_scan` and the other `iceberg_*` path readers), the iceberg table-maintenance
    functions and `quack_serve` / `quack_stop`.
  - The ACL gates the table `SUMMARIZE <table>` reads (it was admitted as table-free while
    returning per-column statistics), the query of `DESCRIBE <query>`, and the table named by a
    parenthesized statement in table position (`(SUMMARIZE t)`, `(TABLE t)`, `(DESCRIBE t)`,
    `(SHOW t)`), which used to gate the keyword instead. A string literal in those positions is a
    file reference. The row-policy rewrite refuses a parenthesized statement reading a policy
    table, and the protected-write guard denies `SUMMARIZE` of one.
  - A subquery inside a MAP literal or a `json_object` argument is gated and row-filtered (it was
    invisible to the ACL walk). The ACL and row-policy walks refuse an AST child of a type they
    have no rule for instead of skipping it, and the column-policy rewrite denies a statement in
    which a covered column sits where it cannot be masked (a MAP or list literal, a lambda, `->>`,
    a `JOIN ... USING` list, ...) instead of forwarding it unmasked.
  - Lockdown judges file literals after `SUMMARIZE`, `DESCRIBE`, `TABLE`, the `PIVOT` / `UNPIVOT`
    statements and `USING` (`MERGE INTO .. USING`, `DELETE .. USING`), and protects the iceberg
    `unsafe_enable_version_guessing` setting.
  - A column- or row-policy rewrite refused for holding `//` says so instead of "could not parse
    statement".
  - The column-policy rewrite masks a covered column in `IS [NOT] NULL`, `TRIM`, `QUALIFY`, an
    aggregate `FILTER` and `JOIN ... ON` instead of denying the statement. It also stops denying a
    CTE, a derived table or an `IN` / `EXISTS` / scalar subquery that reads a same-named column
    from a table with no policy (a staging CTE joined to a masked table, common in dbt): a
    covered-column check now binds unqualified names per query block, innermost first, as DuckDB
    does. `JOIN ... USING` on a covered column stays denied.
  - BREAKING for names holding a dot, an `@` or an escaped quote: a double-quoted or
    backtick-quoted identifier containing a dot (`"a.b"`), an `@` (`"secret@x"`) or its own
    doubled delimiter (`"a""b"`) is refused for ACL-checked users (QoD grants and OPA), users with
    column or row policies, and every caller on a lockdown pool. DuckDB reads each as one name,
    while the access check read `"a.b"` as schema `a`, table `b`, `"secret@x"` as table `secret`
    (a database link) and `"a""b"` as `a""b`, so a grant on schema `a` reached `main."a.b"` and a
    grant on `secret` read, wrote and dropped `secret@x`. The rule is lexical, so it also refuses
    such a quoted COLUMN or struct-field name (`"price.usd"`, `s."a.b"`, common in CSV- or
    JSON-derived tables), in any position but directly after `AS`. An alias (`AS "t.x"`) is still
    accepted, and a remote URL starting with a scheme (`"s3://b/x.parquet"`) passes this screen to
    be refused as the file read it is (see below; a `://` anywhere else, `"other.x://"`, is
    refused here); rename such tables and columns (an `AS` alias only renames an output label).
  - `quack_active_connections()` (every session's running query text and connection id) and
    `quack_server_list()` join the node-control calls reserved to superusers and refused to every
    caller on a lockdown pool.
  - The ACL walk scopes a CTE name to the query that declares it: a CTE inside `ARRAY(...)` or a
    derived table is no longer gated as a table of that name.
  - A CTE name no longer hides a read of the real table of that name. Every name of a `WITH`
    clause was in scope before any body was walked, while DuckDB binds a body's reference to its
    own name, or to a later sibling's, to the real table: `WITH orders AS (SELECT * FROM orders)`
    (common in dbt SQL) read the table `orders` with nothing gated, top level, nested and on a
    write's `WITH` clause. The walk now follows DuckDB 2.0's visibility exactly: a body sees the
    CTEs declared before it, the main query all of them, and in `WITH RECURSIVE` a union body's
    recursive term also sees its own name. The column-policy residual check binds CTE names by the
    same rules.
  - `ARRAY(TABLE t)` and the quantified comparison `x = ANY | ALL | SOME (TABLE t)` read every row
    of t; JSqlParser holds t as a column, so the ACL admitted them with nothing gated (also in
    `SET VARIABLE` values and write sources). The table is now gated; the column-policy rewrite
    denies the form and the row-policy rewrite refuses it on a policy table.
  - The column-policy rewrite no longer schema-qualifies a CTE reference. It printed
    `WITH t AS (..) SELECT .. FROM t` as `.. FROM <schema>.t`, a read of the real table `t` the
    ACL never checked (it saw the CTE), for any principal with a mask policy whose statement
    touched a masked column; where no such table existed the statement failed instead. Table names
    now go out exactly as written. As defense in depth, every rewritten statement (column
    policies, row policies, metadata filter) is refused if it needs a grant on a table or verb the
    original did not, and is re-validated for the same principal in the same ACL mode before it
    reaches a node.
  - BREAKING for principals with a column (mask) policy: `COLUMNS(...)` in any position, the
    unpacked `*COLUMNS(...)`, star patterns (`* LIKE` / `ILIKE` / `NOT LIKE` / `GLOB` /
    `SIMILAR TO`, `t.* LIKE`) and any star inside an expression other than `count(*)` are refused
    where a table with a column policy is in scope: each returned masked columns raw. So are a
    table referenced as a column (`SELECT c FROM customer c`, `main.customer`, `to_json(c)`: the
    whole row as a STRUCT) and a statement in table position over such a table (`(TABLE t)`,
    `(SUMMARIZE t)`). Name the columns instead. `* EXCLUDE (..)` and `* REPLACE (.. AS ..)` (over
    one table, or `t.*`) are now expanded to an explicit, masked column list: the rewrite used to
    drop the modifier (excluded columns came back masked, a replacement was lost), and an aliased
    table's star now expands under its alias (`SELECT * FROM customer c` used to fail on the node).
    A modifier that cannot be expanded exactly over a table with a column policy is refused.
  - DuckDB's method-call syntax on a masked column (`c_email.lower()`, `c.c_email.upper()`, in any
    clause) went out unmasked: JSqlParser holds it as a function with a multi-part name and no
    column. It is now rewritten to the function form and masked (`lower('***')`); a field read of
    a masked column (`c_email.x`) is refused.
  - A `NATURAL` join comparing a masked column is refused, like `JOIN ... USING` on one: joined
    against a guess list it recovered every value of an enumerable masked column (phone numbers,
    dates of birth) with its row.
  - A FROM-first statement (`FROM t`) of a principal with a column policy is refused cleanly
    instead of failing with an internal error.
  - A method call on a masked table's binding (`c.to_json()`, `customer.to_json()`,
    `c.list()`, `c.struct_extract('c_email')`, in any clause) is refused like `to_json(c)`: DuckDB
    hands the function the whole row, every masked column raw.
  - BREAKING for principals with a column policy: an alias column list on a table with a column
    policy (`customer AS c(a, b, e)`, with or without `AS`, in a join or a NATURAL join) is
    refused. It renamed a masked column positionally (`SELECT e` read `c_email` raw) under the
    default lenient resolver. Alias each column in the select list instead; a column list on a
    derived table or a CTE stays accepted, its values masked inside it.
  - BREAKING: a table name DuckDB reads as a file is refused like the string literal it stands
    for (`FROM 's3://b/x.parquet'`): whenever the ACL validates, it is refused to every
    tenant-scoped principal, `*.*.* ALL` included (see the file-access entry below), in every
    position (FROM, DESCRIBE / SUMMARIZE, write and DDL targets). DuckDB 2.0 replacement-scans a
    name it cannot resolve, its parts joined with dots, so a quoted URL (`"s3://b/*.parquet"`,
    `` `file:///d/x.csv` ``) or a quoted path (`"/d/x"."csv"`) read the object or file with the
    node's credentials, while the access check saw a table a wildcard read grant (`*.*.* RO`,
    `<db>.*.* RO`) admits: a raw read of the pool's DuckLake data files, past any row policy.
    Refused now: a name with a part holding `/`, `\`, `*`, `?`, `[` or `{` (a URL's `://`
    included). A real table named like one (`"data_*"`) is unreachable for tenant principals;
    rename it. Known gap: an unquoted relative file name (`x.parquet`, schema `x` and table
    `parquet` not found) is still read as a file under a wildcard read grant.
  - BREAKING for quoted names JSqlParser misreads: the quoted-identifier screen no longer lists
    characters but reads each quoted name back through the access check's parser and refuses it
    unless that reading is the name DuckDB reads. Newly refused: square brackets (`"[secret]"`,
    `"secret]"` were checked as `secret` while DuckDB reads the table `[secret]`) and a quote of
    the other style at a name's edge. A re-validated rewrite is screened only for the quoted names
    the caller wrote, so a star expansion over a column named `a@b` is no longer refused; a star
    over a column whose name holds a dot is refused under column policies (the rewrite could only
    print it as another column).
  - The dbt shape `WITH customer AS (SELECT * FROM customer) SELECT c_email FROM customer` is
    masked instead of refused for a principal with a column policy.
  - BREAKING: tenant users can no longer read or write files by path; a superuser or a
    federated source must do it. Whenever the ACL validates (QoD grants or OPA), a tenant-scoped
    principal, `*.*.* ALL` included, is refused file-reading table functions (`read_parquet`,
    `read_csv`, `read_json`, `glob`, `read_text`, `parquet_metadata`, `iceberg_scan`, ...), a
    path or URL in a table position (`FROM 'x.parquet'`, `JOIN 's3://..'`, `FROM "s3://.."`),
    `COPY` to or from a path, `EXPORT` / `IMPORT DATABASE`, `ATTACH`, and `sql_auto_complete`
    (it lists node directories). These were "unsupported constructs" a `*.*.* ALL` grant
    covered, so a tenant user (the built-in `qod_all_tables` role is `*.*.* ALL`) could read
    anything the node's process and secrets reach (another tenant's DuckLake data files, the
    node's disk) and write files with COPY. A statement that parses is judged from the parse (a
    keyword used as an alias, `FROM range(1) AS values, '/etc/x.csv'`, no longer hides the file
    after it; `x IS DISTINCT FROM 'y'` is a value, not a file); one that does not parse is judged
    lexically and conservatively (any string literal after FROM, JOIN, USING, TABLE, a comma or
    such an opening parenthesis is refused). A quoted name part holding a glob character
    (`"*".csv`, `"data_*"`) is refused whatever its position or extension (a conservative
    refusal: DuckDB reads `"data_*"` without an extension as a table name). Superusers, an
    ACL turned off, the native front door's client data (`scan_data_from_quack_client`),
    federated and Iceberg catalogs read by table name are unchanged.
  - BREAKING: tenant users can no longer install extensions or set path-resolution settings, ACL
    on or off. `INSTALL` (any form), `FORCE INSTALL`, `UPDATE EXTENSIONS` and `LOAD` from a path
    or URL are reserved to superusers (install at node start; `LOAD httpfs` by its bare name still
    works), and so are `file_search_path` (`SET file_search_path = '/etc'; SELECT * FROM x.csv`
    read /etc/x.csv), `home_directory`, `allow_asterisks_in_http_paths`, `ca_cert_file` and the
    server certificate verification settings, all GLOBAL on DuckDB 2.0. tpch's `dbgen` (creates
    and fills tables in any catalog at any scale) is reserved to superusers too. Known gap: only
    lockdown turns off `autoinstall_known_extensions`, so off lockdown a function call or a bare
    `LOAD` of a known extension still installs it.
  - `shell_history()` is refused to every caller, superusers included: before this release a
    node's init SQL reached its DuckDB CLI through stdin, so the history held the object-store
    secret keys, the catalog password and the node token, readable by any tenant user with
    `*.*.* ALL`, and by everyone with the ACL off. The init SQL now goes through `-init`, which the
    CLI does not record (see the `shell_history()` entry above); the refusal stays as defense in
    depth.
  - BREAKING: tenant users can no longer read node state, ACL on or off: `duckdb_secrets()`,
    `which_secret()`, `whoami()`, `duckdb_settings()` / `pg_settings` and `current_setting()`
    (except over a session setting such as `TimeZone` or `search_path`), `duckdb_logs*`,
    `duckdb_log_contexts`, `duckdb_external_file_cache`, `duckdb_temporary_files`,
    `duckdb_databases` / `PRAGMA database_list`, `duckdb_extensions` / `PRAGMA
    extension_versions`, `duckdb_extension_repositories`, `duckdb_external_resources` and
    `pragma_storage_info` are reserved to superusers. They showed credentials or their names
    (`key_id`, hosts, users, unredacted `s3_secret_access_key`), other sessions' statements and
    file paths, and the node's own paths. `duckdb_settings()` is refused rather than filtered, its
    values being reachable through `current_setting()` with a computed name.
  - DuckDB 2.0's `histogram()` / `histogram_values()` table macros run `query_table(source)` in
    their body, so `SELECT * FROM histogram('/etc/x.csv', b)` read any file, and
    `histogram('<table>', col)` any table (a row-policy table unfiltered), for a `*.*.* ALL` tenant
    and on a lockdown pool with the ACL off. Every 2.0 macro is now judged by its body: these two
    are refused in a table position (the aggregate `histogram(expr)` in a select list stays
    admitted), and `duckdb_profiling_settings()` (a macro over `duckdb_settings`) is reserved to
    superusers.
  - `pg_get_viewdef(oid)` and `pg_get_constraintdef(oid)` (DuckDB 2.0 macros over
    `duckdb_views()` / `duckdb_constraints()`, outside the metadata filter) printed the SQL of every
    view and every CHECK expression of the node to any principal enumerating oids. They now need the
    unrestricted `*.*.* ALL` grant, like a direct read of those listings (refused under OPA).
  - On a lockdown pool, a file in table position is judged like a tenant's: from the parse when the
    statement parses, conservatively otherwise. A keyword used as an alias no longer hides a local
    file after the next comma (`FROM range(1) AS values, '/etc/x.csv'`), and a relative path
    (`FROM 'x.csv'`) or a quoted glob (`FROM "*".csv`) is denied; remote object-store URLs stay
    admitted outside the DuckLake buckets.
  - An alias column list on a parenthesized FROM item holding a table with a column policy
    (`(customer) AS c(a, b, e)`, `(customer JOIN orders ..) AS j(..)`) is refused like one on
    the table itself: it renamed a masked column out of the policy's reach.

- **Fixed: an unaliased expression over a masked column no longer fails under column policies.**
  For a user with a column mask, a query projecting a masked column through an unaliased
  expression (`SELECT min(c_phone) FROM customer`, `c_phone || 'x'`) failed on FlightSQL with
  `Binder Error: Values list "_qod_probe" does not have a column named "min"`, and so did any
  `SELECT * FROM (<such a query>) s`: the column-policy rewrite expanded a star over a derived
  table under its own name for the unaliased column, which DuckDB does not bind. A star over
  derived tables only is now kept as written; the derived tables are masked inside it.

- **Fixed: native front door transactions survive a client pause.** Client heartbeats now reach an
  open transaction's node connection too, so a statement after an idle pause longer than the
  node lease no longer fails with "Connection heartbeat lease expired".

- **Fixed: a slow-starting local node is no longer respawned into an orphan.** The local runtime
  records a node as soon as its process starts, before it listens. A reconcile pass in that window
  (more likely with a slow init SQL or a short `QOD_RECONCILE_INTERVAL_SEC`) read the node as dead
  and started a second process under the same node id without stopping the first, which kept
  running untracked, held its port and outlived the manager. A node whose process is alive now
  counts as starting for 120 s after its spawn, and replacing a node stops its old process first,
  including one an earlier manager left running. A node's process is recognized by its start time,
  not its pid alone, so a pid reused by another process after a restart is never adopted or
  signalled; such a process's port is kept out of new nodes until it exits, with a warning naming
  the pid. Kubernetes and fleet nodes were not affected: their
  start returns only once the node is ready, and a pod name or fleet assignment is unique per id.

- **Security: a batched `USE` or `SET search_path` no longer reaches tables outside a user's
  grants.** The access check resolves a bare table name against the pool's default schema, but a
  `USE`, `SET search_path`, `SET schema` (any spelling, including `SET SESSION`, `TO`, `PRAGMA
  search_path`, `RESET`, a backtick-quoted name and the `SET` an `EXPLAIN ANALYZE` carries) in the
  same request moved the node elsewhere first, so
  `SET search_path='db.other'; SELECT * FROM t` read `db.other.t` with a grant on the default
  schema's `t` only, over FlightSQL and the native front door alike. For ACL-checked users such a
  batch is now refused: send `USE` / `SET search_path` as its own statement, which works as
  before. Superusers are unaffected. Every multi-statement request now also starts from the pool's
  default schema, even when it opens with `BEGIN` or `SET`; one opening with `ROLLBACK` / `COMMIT`
  switches to it right after that statement, so a rollback out of a failed transaction still runs.

- **Security (DuckDB 1.x builds only): a backtick outside a string or comment is refused for
  ACL-checked users, users with column or row policies, on lockdown pools and on pools with a
  read-only catalog.** On DuckDB 1.5 a backtick is an operator, not an identifier quote, so with a
  macro named after it the text between two backticks runs: statement separators and function
  calls there were hidden from the access checks. The screen is keyed on the DuckDB version the
  build pins and is inert on DuckDB 2.0, where a backtick quotes an identifier and the edge's lexer
  reads it as one. On 2.0 the edge renders a backtick-quoted identifier as the equivalent
  double-quoted one before the access checks and the column and row policy rewriters see the
  statement, so a backtick-quoted table or column is masked and filtered like its double-quoted
  twin.

- **Security: `SET VARIABLE` can no longer read a table without a grant.** Its value is a query,
  so `SET VARIABLE x = (SELECT ... FROM any_table); SELECT getvariable('x')` returned rows from any
  table the node could reach, with no grant at all: the `SET` passed as table-free control flow.
  A `SET` whose value reads a table is now denied unless the user holds the unrestricted `ALL`
  grant; `SET VARIABLE x = 42` still works.

- **Security: a subquery passed straight to a function is access-checked.** DuckDB's
  `ARRAY(SELECT ... FROM t)` hands its subquery to the function without parentheses of its own, and
  the access check skipped such a subquery entirely, so the statement needed no grant on `t` at all.
  A subquery passed as a function argument is now access-checked like any other read; one inside
  a table function's argument is refused as an unsupported construct.

- **`qod admin reset-password` never starts Postgres.** It used to start the `qod serve` embedded
  Postgres on demand whenever that data dir existed and `QOD_PG_HOST` was unset, so a data dir left
  by an earlier `qod serve` captured the default: on a machine running `qod start` against its own
  Postgres, the reset booted the stale embedded cluster, reset the admins there, reported success,
  and the live manager kept the old password. The default target is now the embedded control plane
  only while its Postgres is running, else the external `QOD_PG_*` one; an explicit `--embedded` on
  a stopped one is refused. Recovering an embedded admin password therefore needs `qod serve`
  running first; against your own Postgres it still works with the manager down.

- **A wrong password on `qod login` says so.** The CLI replaced every 401 message with "session
  expired or invalid, run qod login", including the login endpoint's own answer, so `qod login`
  told you to run `qod login`. The credential-checking endpoints (`login`, `change-password`,
  `forgot-password`, `reset-password`) now show the server's message.

- **The boot banner shows the node lockdown state.** A new `NODE LOCKDOWN` line sits under
  `SQL ACL`. Lockdown is off by default, and without it (and with the ACL off) a tenant can ATTACH,
  LOAD and autoinstall extensions, and read local files, including the node's secret files on
  Kubernetes, and the cloud SDK variables (`AWS_*`, `AZURE_*`, `GOOGLE_*`) a node inherits, which
  nothing on screen said. The catalog password and the federation and object-store secrets are no
  longer in the node environment (see the `QOD_SECRETS_DIR` entry above). The line counts unlocked pools, so a per-pool `lockdown: off` under a
  global `QOD_NODE_LOCKDOWN=true` shows up too.

## 0.9.11

- **Security: a custom admin password now holds on demo stacks.** The bundled demo manifests
  (`bootstrap-demo.yaml`, `bootstrap-demo-minimal.yaml`) declared a superuser `admin` with password
  `admin`. Boot seeds `admin` with your first-boot password, then the demo import replaced it, so
  every demo stack (compose or `qod start` with `LOAD_*`, `qod serve --demo`) accepted `admin` /
  `admin` whatever `QOD_ADMIN_PASSWORD` said, while `admin@localhost.local` got your password. The
  entry is gone: both seeded admins now take the password you chose, and `admin` / `admin` stops
  working wherever you set one. Default runs are unchanged (`admin` / `admin`).

- **The demo banner shows the real admin logins.** It hardcoded `admin` / `admin` and left out
  `admin@localhost.local`. It now lists every seeded admin name, with `admin` as the password when
  the demo defaulted it and `<QOD_ADMIN_PASSWORD>` when you exported one, so a chosen password is
  never printed.

- **Docker launchers accept `QOD_ADMIN_USERNAME` / `QOD_ADMIN_PASSWORD`.** `docker-compose.yml` and
  `scripts/docker/run-docker.sh` only read the short `ADMIN_USERNAME` / `ADMIN_PASSWORD`, so an
  exported `QOD_ADMIN_PASSWORD` was silently ignored. Both names work now and the `QOD_` one wins
  (the `.env` created from `.env.example` always sets the short one). The default stays `admin`, and
  like everywhere else it applies on the first boot only: rotate later with
  `qod auth change-password`.

- **`run-docker-compose.sh` honours remapped ports.** With `MANAGER_PORT` / `EDGE_PORT` set, the
  readiness probe still polled `localhost:20900` (so a manager already running there made the wait
  pass without checking the stack) and the banner printed `:20900` / `:31338`. Both use the
  configured ports now.

- **The CLI config file moves to `~/.qod/config.toml` on every platform**
  (`%USERPROFILE%\.qod\config.toml` on Windows), from the platform config dir
  (`~/Library/Application Support/qod` on macOS, `~/.config/qod` on Linux, `%APPDATA%\qod` on
  Windows). A file at the old location is moved on first use, keeping mode 0600; when both exist the
  new one wins and the old one is left alone. `QOD_CONFIG_FILE` still overrides the path. Data and
  cache dirs do not move.

- **`scripts/` is grouped by audience** (checkout users only). Entry points stay at the top level
  (`run-jar`, `stop-jar`, `spawn-quack-node`, the demo loaders, `install.sh`,
  `kill-quack-nodes.sh`); the Docker launchers move to `scripts/docker/`, release tooling to
  `scripts/release/`, `adbc.sh` and the load tests to `scripts/bench/`, developer shortcuts to
  `scripts/dev/` and the Iceberg fixture to `scripts/fixtures/`. Update any path you scripted, for
  example `./scripts/docker/run-docker-compose.sh`. The Iceberg fixture's compose project name
  changes from `scripts` to `fixtures`, so bring a running fixture down with the old path first.
  `scripts/README.md` describes every script.

- **PAT revoke: a failed statement kill or kill broadcast is now visible.** A committed revoke
  still answers 200 and writes its audit event (the tokens are already dead; a still-running
  statement stays bounded by its own timeout), but a kill or broadcast that throws is now
  WARN-logged instead of silently swallowed, and the `AuthPatRevoke` audit event's detail gains
  `killFailed` and `broadcastFailed` (`true` / `false`) so `killedStatements: 0` is
  distinguishable from nothing-to-kill. Refs #86 (items 2 and 4).

### Contributors

Thanks to the external contributors whose work ships in this release:

- [@Shindora](https://github.com/Shindora) (#150)

## 0.9.10

- **BREAKING: the user account field `role` is now `kind` on every surface.** The
  `qodstate_user.role` column (admin | user, the management-rights flag, never an RBAC role) is
  renamed `kind` by Liquibase `0045`. REST `user/create`, `user/update` and `user/list` carry
  `kind`, and a request still sending `role` is refused with 400 naming the new field instead of
  being silently read as `kind=user`. The CLI takes `--kind`, and `qod user create --role` now
  names an RBAC role to attach. MCP takes `kind`. A manifest user entry uses the key `kind`, and
  the old key is refused. The SQL dialect is unchanged (`ADMIN`). The boot config `admin.role` /
  `QOD_ADMIN_ROLE` is renamed `admin.kind` / `QOD_ADMIN_KIND`; the old env var is now ignored. A
  custom `QOD_AUTH_DB_SYSTEM_QUERY` or `QOD_AUTH_DB_TENANT_QUERY` that selects `role` from
  `qodstate_user` must select `kind`, or boot fails. The session JWT `role` claim and the login
  and whoami responses are unchanged.

- **Upgrade: stop every manager replica, then start them all on this version.** There is no rolling
  upgrade across this release: once Liquibase `0045` renames the column, a replica still on the
  previous version can no longer authenticate anyone, because its auth queries select `role`.

- **Every tenant now carries four protected built-in roles and groups.** The role `qod_all_tables`
  holds one permission, `ALL` on `*.*.*`; the role `qod_no_tables` holds nothing; the group
  `qod_all_pools` holds one tenant-wide pool grant (every pool of the tenant); the group
  `qod_no_pools` holds nothing. Their definition (delete, permissions, column and row policies,
  role bindings, pool grants) is refused with 409 `builtin_protected`, while adding and removing
  users stays allowed. The `qod_` name prefix is reserved for them, case-insensitively: creating a
  role or group with it answers 400 `reserved_name`. They are seeded on tenant create, on manifest
  import, and by a boot backfill for existing tenants, which renames any user-made row already
  holding a built-in name to `<name>_renamed` and folds a pristine legacy `admin` role (exactly
  `ALL` on `*.*.*`, no policies) into `qod_all_tables`, moving its users and groups over. New
  tenants no longer get an `admin` role.

- **Roles and groups are chosen when a user is created.** REST, CLI (`--role` / `--group`,
  repeatable), MCP, the SQL dialect (`CREATE USER ... ROLES r1, r2 GROUPS g1`) and the admin UI
  take the lists of role and group names. An omitted list defaults to `qod_all_tables` and
  `qod_all_pools`, which gives the new user full data access to every table and every pool of the
  tenant; pass narrower lists (for example `qod_no_tables` / `qod_no_pools`) to start from
  nothing. An explicitly empty list is refused (400 `roles_required` / `groups_required`), as is an
  unknown name. Superusers take no lists, and SCIM provisioning and manifest import attach no
  defaults.

- **Manifest export refuses while any tenant holds a user-made `qod_` role or group.** Such a row
  (left from before the prefix was reserved, or renamed `<name>_renamed` by the boot backfill,
  which keeps the prefix) cannot be replayed by an import, so the whole export answers 400
  `reserved_name` and lists the offending rows instead of producing a manifest that fails later.
  Rename those rows by hand, then export again.

- **Tests run from a git worktree.** A forked `sbt test` in a worktree now finds libduckdb through
  the main checkout's `.duckdb` cache, and a native library that cannot load fails the statement
  with an error instead of hanging the suite.

- **Per-tenant OPA authorization.** `qod tenant set-acl` (or `POST /api/tenant/setAcl`) hands a
  tenant's data-access decisions to its own OPA server: pool access at handshake and table access
  per statement, with QoD grants ignored for that tenant. It fails closed (only a literal
  `allow == true` admits; an outage or timeout is `UNAVAILABLE`, never a permission error), and
  superusers never reach OPA. Configured by `QOD_ACL_MODE`, `QOD_OPA_URL`, `QOD_OPA_TIMEOUT_MS` and
  `QOD_OPA_CACHE_TTL_SEC`; `qod tenant opa-test` is a dry run. A starter policy is in
  `examples/opa/`.

- **The admin password is set once, at first boot, and never stored.** Admin rows are seeded only
  when missing and never rewritten, and there is no built-in default: with `QOD_ADMIN_PASSWORD`
  unset a missing admin is not seeded. `qod start` / `qod serve` prompt for it on first boot (or
  take it from the shell) and refuse without either. Before, it sat in plaintext in `config.toml`
  and a restart re-hashed it, silently undoing `qod auth change-password`. Recover a lost one with
  `qod admin reset-password`, which works with the manager down.

- **`qod start` / `qod serve --with-starflow` run Starflow next to the manager**, installed on first
  use, its metadata in a `starlake` database on the manager's Postgres, paired for SSO, REST and
  FlightSQL. The compose twin is the `starflow` profile (`STARFLOW_ENABLED=true`). Startup banners
  now link to the client connection docs instead of printing connection strings.

- **Fleet servers can run as Docker containers.** The `starlakeai/quack-on-demand-worker` image runs
  `qod fleet join` with DuckDB, capacity follows cgroup limits, `QOD_FLEET_NODE_PG_HOST` /
  `QOD_FLEET_NODE_PG_PORT` rewrite the Postgres address in assignments, and the
  `docker-compose.fleet.yml` override runs the bundled stack in fleet mode with two workers.

## 0.9.9

- **Security: a personal access token on the catalog endpoints no longer runs as superuser.**
  The guard admits a PAT on `/api` wherever its owner's session would be admitted, but the catalog
  preview, data diff, undrop and restore handlers resolved their executor identity through the
  session-only lookup, and a credential it could not resolve ran as the synthetic superuser. A
  tenant-admin PAT therefore read any table of its tenant's databases with no per-table ACL, no
  column masking and no row filtering, and undrop and restore wrote as superuser; the PAT's own
  restriction (pools, maxRows, branchOnly) was dropped too. The tenant boundary held. The same
  applied over MCP: an agent's `restore_snapshot` and `undrop_table` curry its PAT into these
  handlers, so they ran as superuser; they now run as the PAT's owner and can answer `acl_denied`
  where they used to succeed. These handlers now resolve the caller in one place (`RestCaller`):
  the static key runs as the system caller, a session as its user, a PAT as its owner with its
  restriction and id (its maxRows also caps the preview and diff page), and any other token is
  refused with 401 before a statement runs. The restore dry run and the branch change counter
  still run as the system caller, and return aggregate change counts only.
  The branch endpoints (create, changes, propose, merge, discard) had the same fallback: a token
  that resolved as neither a session nor a PAT (a session expiring between the guard and the
  handler) acted as the superuser admin, able to approve a merge. It is now refused with 401
  before the branch service runs. A PAT created with `--branch-only` can no longer merge a branch
  (merging writes main): 403 `branch_only_token`.

- **Security: a user named "superuser" no longer bypasses the data-plane checks.** The routed
  executor behind the catalog endpoints and the MCP data tools granted the synthetic superuser
  set (no ACL, no column masking, no row filtering, no protected-write guard) to any caller whose
  user name was `superuser`, and user names are not reserved: a tenant admin could create such a
  tenant user and use its session or PAT. Privilege now comes from a typed system flag set only
  for the static key and the two internal system legs above, never from a user name.

- **The native client finds libduckdb without relying on a build-machine path.** libquackwire
  links libduckdb dynamically, and the only library path baked into a vendored binary is the cache
  directory of the machine that built it. `run-jar.sh` and `qod start` / `qod serve` cover this by
  putting their cache on the loader path, but a JVM started through a bash script on macOS never
  sees `DYLD_LIBRARY_PATH` (System Integrity Protection strips it), so `sbt test` and similar
  launches failed to load libquackwire. The manager now loads the pinned libduckdb first, from
  `$DUCKDB_CACHE_DIR/<version>/lib` or `./.duckdb/<version>/lib`, which the loader then reuses for
  libquackwire; the version is read from a stamp now bundled next to the natives. Finding nothing
  falls back to the loader path as before.

- **BREAKING: `qod agent` is now `qod fleet join`, with no alias.** The fleet server process moved
  under `qod fleet`; its flags and `QOD_FLEET_JOIN_TOKEN` are unchanged, and so is its default state
  directory, so an upgraded server still reaps a node orphaned by the previous version. **Before
  upgrading `qod` on a fleet server, change its unit file or launcher from `qod agent ...` to
  `qod fleet join ...`**: 0.9.7 and 0.9.8 shipped `qod agent`, which now fails with "No such
  command". The version a server reports is now `qodVersion` everywhere: in the heartbeat body, in
  `GET /api/fleet/servers` and the admin UI (was `agentVersion`), and in the
  `qodstate_fleet_heartbeat.qod_version` column (renamed by Liquibase `0043`). A server still on
  0.9.7 or 0.9.8 keeps heartbeating (its `agentVersion` is ignored, not rejected) and is simply
  listed without a version until it is upgraded.

- **DuckDB upgraded 1.5.5 -> 1.5.6** across every pinned layer: the DuckDB JDBC driver
  (`1.5.6.0`), libquackwire rebuilt against libduckdb 1.5.6 (`1.5.6-7e80f7ffcc98-1`; the
  duckdb-quack pin is unchanged, DuckDB 1.5.6 ships the same `7e80f7f` quack extension), and
  the runtime DuckDB CLI fallbacks (`run-jar.sh`, `run-jar.ps1`, `qod start --demo`, the K8s
  node image). The node wire protocol is unchanged. DuckLake picks up the 1.5-line backports
  (inline flush with hive partitioning, stale-schema invalidation, a Postgres metadata query
  fix).

- **Iceberg sources: AWS credentials for Glue, S3 Tables and sigv4.** These catalogs sign with
  AWS SigV4, but the typed source had nowhere to put AWS credentials: no secret was rendered, so
  DuckDB either failed the attach (`Could not find a valid storage secret`, `... does not have a
  region`) or signed with the node's default s3 secret, usually QoD's own storage credentials. A
  typed `iceberg_rest` source now takes `awsCredentials` (`config` with `awsKeyId` +
  `awsSecretAccessKey` [+ `awsSessionToken`], or `credential_chain`), `awsRegion` (required for
  glue and sigv4, read off the ARN for s3_tables) and `awsScope`, rendered as a `TYPE s3` secret
  named on the ATTACH. The scope is mandatory: DuckDB breaks ties between equally matching S3
  secrets by name, so an unscoped `qod_ice_<alias>` would outrank the node's own `quack_s3` on
  every S3 read. Available over REST, `qod federation create --aws-*`, the MCP admin tool and the
  admin UI, which now also explains what Warehouse means for glue (account id) and s3_tables
  (table bucket ARN). A stored source without AWS fields renders unchanged.

- **Read-only management views for external Iceberg catalogs.** An attached `iceberg-rest`
  federated source can now be browsed the same way as the tenant-db's own DuckLake catalog:
  schema and table listing, table detail (columns and data/delete files), snapshot history,
  preview at a past snapshot, and a row-level diff between two snapshots. New REST routes under
  `/api/catalog/tenant/{tenant}/database/{db}/iceberg/{alias}/...`, `qod catalog ... --iceberg
  ALIAS`, and an optional `iceberg` argument on the MCP `table_history` and `describe_table`
  tools. Admin-only (tenant admins and superusers); preview and diff run as the calling identity,
  so ACL, CLS and RLS apply exactly as on a normal query. Snapshot ids are strings everywhere on
  the wire, since Iceberg ids are random 64-bit values too large for a JSON number to round-trip
  safely. Table detail is current-snapshot only; time travel lives in preview (`--as-of` /
  `--as-of-ts`, no `--as-of-tag`) and diff. New setting `QOD_CATALOG_ICEBERG_DIFF_MAX_FILES`
  (default 200) refuses a diff (413) once either snapshot has more data files than that, since the
  diff scans both versions in full. Iceberg format v1 tables are refused everywhere in these views
  (400), because v1 carries no per-snapshot sequence number for history ordering and paging to use.
  DuckLake-only operations (restore, undrop, tags, schema diff, catalog-wide snapshot list) are not
  exposed on an Iceberg source; DuckDB's Iceberg extension does not support them.

- **Admin UI: the catalog is one click away, Iceberg included.** The top menu has a Catalog link,
  and the catalog shown inside a database (Tenants > tenant > Databases > table count) now lists
  that database's external Iceberg catalogs too; an Iceberg namespace is picked from a dropdown.
  The selected schema or namespace is readable in dark mode.

## 0.9.8

- **Security: a session expiring mid-request no longer gains superuser access (#130).** Handler
  gates re-resolved the caller's token and read "no scope" as "static `QOD_API_KEY`, unrestricted",
  which is also what a session that expired or was revoked after the API guard admitted it looked
  like. A tenant admin could reach the superuser-only manifest export, see every tenant in the
  tenant, history, usage and audit listings, and pass the tenant-scope gates on RBAC mutations. The
  lookup handed to handlers (REST, MCP, federated sources and the module SPI) now answers "no scope"
  for the configured static key only; any other token that does not resolve gets no privilege. The
  guard now resolves the credential once, so an expiry between its admin check and its tenant check
  can no longer admit a request as admin while skipping the tenant check. Module SPI note:
  `ManagerContext.scopeOf` now resolves PATs and never returns `None` for anything but the static
  key; modules that treat `None` as unrestricted become correct without changes.

- **Security: `query()`, `query_table()` and `ducklake_*` table functions are denied to
  tenant-scoped principals (#128).** These functions name their target in a string the ACL parser
  never sees. Under the tenant `*.*.* ALL` wildcard they read a sibling tenant's catalog that the
  same wildcard refuses when named directly (unparseable statements took the same path), and
  `ducklake_*` calls could read or maintain any catalog by name. For a principal with row or column
  policies they also bypassed RLS and CLS, whether or not `acl.enabled` is on. They are now refused
  for every tenant-scoped principal, lexically, so an unparseable statement cannot slip through.
  Superusers are unaffected. Tenant users lose `ducklake_*` calls on their own catalog too.

- **Branch merge: a main write landing mid-merge is no longer silently lost (#129).** A merge
  validated its change set against main snapshot S and then committed with nothing tying the commit
  to S. DuckLake pins a transaction's snapshot at its first read, not at `BEGIN`, and its commit
  check misses a concurrent insert, update, delete or `ALTER` on a table the merge drops, so a
  racing main write was overwritten or dropped. A trigger on `ducklake_snapshot_changes` in the
  parent catalog database (schema `qod_merge_fence`) now refuses the merge commit unless it lands
  directly on S; the merge answers `409 concurrent_write` and can be re-proposed. Any main commit in
  that window refuses the merge, including writes to unrelated tables.

- **Fleet: joining servers must be approved (#125).** A fleet server takes nodes, and with them the
  metastore credentials, only once approved; the join token alone is no longer enough.
  `QOD_FLEET_AUTO_APPROVE` (CIDRs) approves servers whose heartbeat comes from inside the list; the
  default `0.0.0.0/0,::/0` keeps existing fleets working and logs a warning at boot, and an empty
  list approves nobody automatically. `QOD_FLEET_TRUSTED_PROXIES` names the proxies whose
  `X-Forwarded-For` is trusted. Admins approve with `qod fleet approve <name>`,
  `POST /api/fleet/server/approve` or the Approve button on the Servers page. An approval is bound
  to the source address it was granted to: a heartbeat from another address is refused
  (`409 source_change_refused`) unless that address is in the list or the server is drained with no
  node. Migrations 0041 and 0042 run on upgrade; existing servers are backfilled as approved.

- **Fleet: reconcile repairs a node row that still names the previous server.** A manager that died
  between a fleet claim and the node-row write left the row pointing at the old server, so health
  probes and queries went to a dead address while the real node sat idle. Reconcile now takes the
  address and token from the server holding the assignment and rewrites the row.

- **`qod` names its profile file, and `qod agent` suggests fixes.** Every command prints the profile
  in use and the config file it read, on stderr so `--json` output stays clean. A failed agent
  heartbeat prints a one-line likely cause and fix (https against the plain-HTTP port, DNS, refused
  connection, timeout, untrusted certificate, wrong join token, pending approval and each approval
  conflict), once per distinct failure.

## 0.9.7

- **Fleet runtime: run nodes on bare servers, no Kubernetes (#123).** `QOD_RUNTIME_TYPE=fleet` plus
  `QOD_FLEET_JOIN_TOKEN`. Linux and macOS servers join by running `qod agent`, which heartbeats the
  manager (`POST /api/fleet/heartbeat`, header `X-Fleet-Token`) and runs the one node its reply
  assigns through the bundled spawn script, bound to `QOD_NODE_BIND`. The manager claims a free
  server whose reported memory fits the node, waits for the agent to report it running, and tracks
  liveness on the database clock so HA replicas agree. With no free server the slot stays pending
  and reconcile fills it as soon as a server joins. A server silent past `heartbeatTimeoutSec` is
  unroutable but kept; past `reassignAfterSec` its node is respawned elsewhere in one store
  transaction, and when no other server qualifies the dead holder keeps its assignment, so a server
  that comes back resumes its node with no restart. A partial or cancelled spawn rolls back the
  nodes it started. A known server name reporting a new address is refused unless drained.
  `QOD_FLEET_EPHEMERAL=local` runs maintenance and merge nodes on the manager host. Operators get
  `qod fleet servers | drain | undrain | remove` and a Servers page in the admin UI with pending and
  server badges on pools. HA accepts the fleet runtime. Manager-to-node traffic is plain HTTP, so
  fleet mode needs a private network.

- **Native Quack front door: statement, session and kill lifecycle fixes (#121).** Twelve findings
  from an external audit, each pinned by a regression test. `BEGIN` closed its own transaction link,
  so every later statement of a client transaction reused a dead connection. The idle sweeper read
  the clock and session table once at listener start and never again. A gen-1 `APPEND` whose `USE`
  prelude failed escaped as a `MatchError`. Admin results closed their link before the client could
  fetch them. An admin kill of a statement inside a client transaction was a no-op; it now
  disconnects the transaction's link and fences the session until a `ROLLBACK` succeeds, so no later
  statement can silently auto-commit on a fresh connection. Node load accounting leaked a phantom
  in-flight request when a client dropped mid-call. The router's session registry was never closed
  on either edge; the front door and the Flight edge now close and sweep it. The RBAC effective-set
  cache keyed JWT claims by `Set.hashCode`, which collides (`"Aa"` / `"BB"`); the key now carries the
  claim sets themselves.

- **`qod agent` says when it reaches the manager.** It printed nothing on success, so a healthy
  agent looked identical to one silently waiting. It now logs `connected to manager <url> as server
  '<name>'` on its first successful heartbeat and `reconnected ...` on the first success after any
  failed one (network error or non-2xx reply), once per transition.

- **Fleet: see which server runs each node and each statement.** New `qod node list`, one row per
  node with its `server` and `serverState` (`--tenant` / `--pool` filters, `--json`). Statement
  history records now carry `serverName`, stamped from the node id when the statement is recorded,
  returned by `/api/node/statements` and `/api/profile/statements` (so `qod node statements` shows
  it) and shown as a Server column on the admin UI's Recent statements table when any statement ran
  on a fleet server. Empty on the local and Kubernetes runtimes. The persisted statement search
  (History page) does not carry it yet.

- **A restarted manager keeps the nodes that are still running.** The control-plane store read node
  rows back keyed by the tenant's display name, while pools are keyed by the tenant id, so after a
  restart every node of a tenant whose display name differs from its id (`acme` / `Acme
  Corporation`) was dropped from the in-memory pool. The row stayed and reconcile adopted the node,
  but never wrote it back, so the pool showed no nodes and routed nothing. On the fleet runtime the
  agents looked as if they never reconnected, even after restarting them; adopted Kubernetes pods
  were hit the same way. Node rows are now keyed by tenant id.

- **A manifest can reference an existing tenant by its id.** Import validation knew database
  tenants only by display name, so a partial manifest (users, roles or groups without their tenant)
  naming `tenant: acme` was refused with `tenant 'acme' not in YAML or DB` whenever the display name
  differed. The exporter writes ids, so its own output could fail to re-import this way. Both forms
  are now accepted.

- **The FlightSQL and Quack `tenant` parameter is the tenant id, nothing else.** The handshake
  swapped a value shaped like a legacy surrogate id (`t-<hex>`) for the tenant's display name
  before looking up the pool, which could only miss since pools are keyed by id. The branch and
  `Names.looksLikeTenantId` are gone.

- **`QOD_HIBERNATE_SWEEP_SEC` and `QOD_HIBERNATE_IDLE_MIN` are honoured again.** The
  `quack-on-demand.hibernation` block had no camelCase pureconfig hint, so the derived reader looked
  for `sweep-seconds` / `default-idle-minutes`, found neither, and kept the defaults (300 s sweep,
  no manager-wide idle minutes) whatever the environment said; only the single-word `enabled` key
  was read. `HibernationConfigSpec` loads a camelCase overlay so a missing hint fails the build
  instead of the operator's configuration.

## 0.9.6

- **`ATTACH ... (TYPE quack)` now works for users holding column policies, and their masks hold on
  the pushed-down scans (#114, second report).** Two gaps behind one symptom. First, the column-level
  security rewriter runs the attach-time catalog sync (`duckdb_tables() UNION ALL duckdb_views()`)
  through its column resolver, which cannot model a table function and reported a parse failure,
  denied fail-closed: `column policy rewrite could not parse statement`. A statement that reads no
  physical table, only the four filterable catalog functions, now passes that rewriter (decided on
  the ACL parser's complete walk, so a policy-bearing table hidden in any subquery still reaches the
  resolver; batches and other table functions keep the fail-closed path). Second, and worse once the
  first was fixed: the quack client pushes every scan down as `SELECT #1, #2 FROM <table>`, DuckDB
  positional references with no column names, so the resolver saw nothing to mask and forwarded the
  scan unmasked. Positional references are now resolved against the table's physical column order
  before the mask runs, for the one shape whose numbering is unambiguous (a single-table SELECT with
  no join, subquery or set operation, `#n` in the projection, WHERE or an expression); a `#n` as an
  ORDER BY, GROUP BY or HAVING term, in a join or derived table, out of range, or on a table the
  catalog does not know is denied rather than guessed. `QuackCompatibilitySpec` attaches with a
  column mask and a row policy in force and asserts the masked value on a pushed-down scan.

- **Bare references to DuckDB's system views no longer pass a schema-wide grant.** DuckDB keeps
  default views in the `system` catalog's `main` and `pg_catalog` schemas, both on the unqualified
  search path, so `FROM sqlite_master` (every catalog's DDL), `FROM pg_class` / `FROM pg_attribute`
  (every catalog's relation and column names), `FROM duckdb_databases` (every attached catalog and
  its path) and the rest resolve on a node whenever no table of that name shadows them. The ACL
  parser qualified such a name as `<session>.<schema>.<name>` and grant-checked that, so a
  `acme.*.* RO` grant admitted an unfiltered read of the system view. All 36 default views of DuckDB
  1.5.5, plus any `duckdb_` / `pragma_` / `sqlite_` prefixed bare name, are now marked unsupported
  (denied without a wildcard ALL grant, flag on or off), completing the `duckdb_tables` case of
  0.9.5. A three-part name under a real catalog, and an explicit `pg_catalog.X` (the documented,
  schema-grant-gated surface), are unchanged. `DuckDbSystemViewsSpec` pins the list against the
  `duckdb` CLI so a DuckDB bump that adds a view fails the build.

## 0.9.5

- **Native `ATTACH ... (TYPE quack)` now works for ordinary users (#114).** The DuckDB quack
  client syncs the remote catalog on attach with `duckdb_tables() UNION ALL duckdb_views()`, and the
  ACL gate denied that query for every principal without a `*.*.*` ALL grant (`unsupported
  constructs (deny, fail-closed): table function duckdb_tables`), so only superusers could attach.
  The filtered-metadata rewriter now covers DuckDB's four catalog functions (`duckdb_tables()`,
  `duckdb_views()`, `duckdb_schemas()`, `duckdb_columns()`) the way it covers `information_schema`:
  an unqualified, argument-free call in a read-only statement is narrowed to the session catalog
  (`database_name = '<session>'`) and the principal's Read-covering grants, under the same
  `QOD_ACL_FILTERED_METADATA` flag. An attached catalog therefore lists only the tables the user is
  granted; an ungranted table is absent on the client rather than described. Fail-closed as before:
  calls with arguments, qualified calls (`main.duckdb_tables()`), `ROWS FROM`, positions the
  rewriter cannot reach, and a catalog function riding inside a write or DDL statement are denied.
  Also closed while here: the bare spelling `FROM duckdb_tables` (no parentheses), which DuckDB
  resolves to the same function, used to be qualified as an ordinary table and admitted under any
  schema-wide grant, exposing the DDL of every catalog on the node. The ACL parser now marks the
  unqualified, `main.` and `system.main.` spellings unsupported (denied without wildcard ALL, flag on
  or off). `QuackCompatibilitySpec` drives the real DuckDB CLI through the real
  `PostgresAclValidator` with narrow grants instead of a stand-in that admitted everything, and
  `QuackClientSyncFunctionsSpec` pins the vendored client's sync queries to the filterable set, so a
  client bump that syncs through an unlisted function fails the build instead of re-opening #114.

## 0.9.4

- **External Iceberg REST catalogs as a typed federated source.** A tenant-db can now attach an
  Iceberg REST catalog (`qod federation create TENANT DB --alias icelake --type iceberg-rest --uri
  ... --warehouse ...`, `POST /api/tenants/{tenant}/tenant-dbs/{tenantDb}/federated-sources` with a
  typed `config`, the admin console's federation section, or `sourceType: iceberg_rest` in a
  control-plane manifest) instead of hand-written `setupSql`. QoD renders the `ATTACH` itself, so
  the catalog is governed like any other: ACL grants reference it as the first segment of a
  three-part table ref, and every statement goes through the usual routing pipeline. A new `iceberg_rest` source defaults to **read-only**, which
  is enforced twice: `READ_ONLY` on the rendered `ATTACH` (engine-level, from the next node spawn)
  and a new edge screen that refuses a write it can resolve against a read-only catalog before it
  reaches a node. Credentials stay in the federation secret store, never in the rendered SQL a
  `kubectl describe` or an error message can echo. A catalog that is unreachable at node spawn no
  longer disappears silently: the node still comes up healthy serving its other catalogs, the real
  DuckDB error is reported on the node and on the source, and the next health probe re-attaches it
  without a restart.

- **BREAKING: every federated source alias must now be a plain lowercase identifier.** The rule
  that already applied to tenant, tenant-db and pool names (ASCII letters, digits and underscore,
  starting with a letter or underscore, 1..63 chars, stored lowercase) now applies to federated
  aliases too -- **`sql` sources included, not only the new `iceberg_rest` ones**. DuckDB treats
  catalog and secret names case-insensitively, so `Sales` and `sales` were two rows whose second
  `ATTACH` failed at node spawn, and a hyphenated alias needed hand-quoting to attach at all.
  What changes for an existing install:
  - Creating a source with a hyphen, a dot, or an over-63-char alias (`--alias ext-s3`) now
    returns `400` where it previously worked. Pick an identifier alias (`ext_s3`).
  - A mixed-case alias is rewritten to lowercase in place on its next upsert. `Sales_Lake` and
    `sales_lake` resolve to one row rather than minting a second.
  - A source **already stored** under an alias the rule rejects stays editable: an update naming
    that alias keeps the stored spelling and applies the edit, through REST, CLI, MCP and manifest
    import alike. Only its NAME is frozen -- renaming it to a valid alias still means delete and
    recreate, and because the alias is the catalog segment of every role permission, that also
    means re-granting.
  - The manager reports every stored alias the rule would reject or rewrite at boot, at ERROR, so
    an upgrade tells you which rows are affected before you go looking.

- **Encryption at rest for tenant databases.** `qod database create --encrypted` (REST
  `"encrypted": true`, the same switch on the admin console's create form, `encrypted` in a
  control-plane manifest) makes a `kind=ducklake` database write encrypted Parquet, with DuckLake
  minting a key per file into its own catalog, and a `kind=duckdb-file` database an AES-256-GCM
  encrypted file whose key QoD mints per database (or you supply with `--encryption-key`). The key
  is never readable back through any API, so an exported manifest cannot recreate an encrypted
  `duckdb-file` database. `kind=memory` is refused. Encryption is create-time only in both
  directions for both kinds, since neither engine can encrypt or decrypt a database in place: there
  is no `encrypted` field on `database/update`, a manifest import that flips it is refused, and a
  pre-attach guard turns a control-plane row that disagrees with the catalog's recorded
  `ducklake_metadata.encrypted` into one clear message instead of a DuckDB error repeated once per
  node spawn. A branch inherits its parent's encryption. `QOD_REQUIRE_ENCRYPTION=true` (default
  off) refuses any create that does not ask for encryption, gating creates only so existing
  databases keep working. Encrypted nodes load `httpfs`, because DuckDB needs OpenSSL for a
  writable encrypted file. **Kubernetes upgrade note:** node credentials (`pgPassword`, and
  `encryptionKey` for encrypted `duckdb-file` databases) now reach a pod through a per-pool Secret
  instead of the pod's plain environment, and pods created by an earlier manager are not migrated
  in place, so restart every node after upgrading. The trust boundary is stated in the README:
  whoever can read the control-plane Postgres can decrypt the data, for both kinds.

- **Native Quack protocol front door (Epic 5).** Any DuckDB that carries the `quack` extension
  (the CLI, the Python package, an embedded DuckDB) can now `ATTACH 'quack:<manager>:9494' AS qod
  (TYPE quack, TOKEN 'tenant=<t>&pool=<p>&user=<u>&password=<pw>')` or call
  `quack_query('quack:<manager>:9494', ...)` against the manager directly, with no driver in
  between, and join the attached catalog with its local tables. The token string is the same
  set of parameters a FlightSQL JDBC URL takes after `?` (`tenant`, `pool`, `user`, `password`,
  or `token=<OIDC JWT>`, plus `superuser=true` for the system realm). Identity goes through the
  Flight edge's own handshake (extracted into a shared `EdgeHandshake`), and every statement runs
  through the same routing pipeline as FlightSQL (`FlightSqlRouter.executeWith`, the pipeline
  generalized over the node call): ACL, column and row policies, metadata filtering, lockdown,
  author stamping, retry, statement history, audit (source `quack`), kill and scale-to-zero
  wake-up all apply unchanged. The manager relays per statement: it parses only the Quack header
  and the small request messages, opens one raw node connection per statement with the client's
  own protocol hello, and forwards the node's result bytes to the client untouched, so it never
  encodes a DuckDB chunk and has no protocol version of its own (both the shipped generation 1
  extension and the current upstream generation 3 wire are accepted). A generation 1 `INSERT`
  into an attached table (shipped as an APPEND) is authorized as a write on the named table
  before any byte reaches a node, and admin-dialect statements are answered by the manager and
  rendered through a node. New `quack-native` config block (`QOD_QUACK_ENABLED`, `_HOST`,
  `_PORT` default 9494, `_TLS_ENABLED` default false because the DuckDB client only speaks plain
  HTTP to loopback hosts, `_TLS_CERT_CHAIN`, `_TLS_PRIVATE_KEY`, `_MAX_HEARTBEAT_SEC`,
  `_MAX_BODY_BYTES`); the port is exposed in the Dockerfile, docker-compose and the helm chart
  (`service.quack`, `quack.enabled`, `quack.tls.enabled`); the boot banner, `qod serve`'s connect
  box and the pool page's connection card print the `ATTACH` string. Sessions are per replica
  like FlightSQL sessions, so an HA deployment needs a session-sticky balancer in front of the
  port. Known upstream client limitation (extension `40de7ba`, DuckDB 1.5.4): multi-column
  results larger than the inline batch (about 24k rows) fail inside the client with
  `Attempted to access index 1 within vector of size 1`, against a raw node as well; single-column
  results of any size and multi-column results that fit inline work. Covered by an end-to-end
  spec that drives the real DuckDB CLI and the `uv`-provisioned Python client through the front
  door to a real `quack_serve` node. Design note:
  `docs/superpowers/specs/2026-09-20-native-quack-front-door-design.md`.

- **FlightSQL edge no longer mis-surfaces two DDL/DML edge cases as opaque or drifted errors.**
  DuckDB (1.5.x) does not stream every non-result statement as the single-row `Count BIGINT`
  the edge advertises: BEGIN, COMMIT, DROP and ALTER stream a single-row `Success: BOOLEAN`
  instead (a split that does not track the classifier's Read/Write/Ddl buckets - CREATE INDEX
  streams Count but DROP INDEX streams Success; VACUUM/ANALYZE/SET share the DuckDB-level split
  but are always probed and advertised correctly, so they never drift). This tripped ADBC's
  advertised-vs-actual schema check (`FlightSQL endpoint returned inconsistent schema`) and, on
  a stamped ducklake write whose result had already streamed, could crash the DoGet stream
  entirely after the first batch. Both are now handled at the one place literal and prepared
  statements funnel through: a `Success: BOOLEAN` result (any row count - DuckDB can report zero
  materialized rows for the shape) is coerced to the advertised `Count: int64 = 0` before
  streaming, with a WARN if that ever discards real row data (believed impossible for DML/DDL).
  Separately, a stamped write's COMMIT epilogue losing a genuine DuckLake write-write conflict
  (the same "contains conflict" marker `CatalogRestoreHandlers.isConflict` already relies on) is
  now classified as a retryable `UNAVAILABLE` ("concurrent write conflict committing the
  transaction; retry the statement") instead of an opaque internal error - but only for that
  known-transient signature: any other commit-time failure (disk full, a corrupted catalog,
  revoked write credentials) still fails closed to the errorId'd internal error, now always
  logged at ERROR with its own correlation id so an operator sees it even at the manager's
  default quiet log level. Neither statement kind ever carried a meaningful row count and the
  underlying DuckLake write race itself is not retried by the manager. Fixes #106.
- **HA: PAT kill broadcasts are chunked.** Revoking a token cascades the kill of its running
  statements to the other replicas over the `qod_pat_kill` NOTIFY channel. Postgres caps a
  NOTIFY payload at 8000 bytes, so a large revocation cascade (roughly 190+ ids) used to be
  dropped with a WARN and the remote statements ran on to their own timeouts. The id set is now
  sent in batches of 100 (about 4 KB each), one NOTIFY per batch; receiver and payload schema are
  unchanged. Refs #86 (item 1).
- **Federation store connections now carry connect/socket timeouts, and restore() no longer
  resolves the federation blob for tenant-dbs that have no federated sources.**
  `FederatedSourceStore` opened a fresh JDBC connection per call with no `socketTimeout`, so a
  half-dead federation Postgres could hang any caller indefinitely - including manager boot,
  since `PoolSupervisor.restore()` re-resolves the federation blob per tenant-db on every boot
  and HA topology NOTIFY. The store's connections now carry `connectTimeout`/`socketTimeout`
  (10s/30s, never overriding a value the caller's URL already sets), `restore()` skips
  resolution entirely for a tenant-db with no federated sources (one cheap set-query per
  restore instead of a connection per tenant-db), and the resolution that does happen is bounded
  by a 15s timeout, degrading to the existing WARN-and-fallback path instead of hanging. Fixes
  #101.
- **`qod stop` sweeps an orphaned embedded control-plane postmaster** left behind by
  an abrupt JVM death (an orphan case mostly seen on Windows). The pid is checked
  twice before anything is signaled: a pid of 0 or negative is refused outright
  (those have process-group-wide meanings to `os.kill`, never a single targeted
  process), and the pid must still identify as a `postgres`/`postgres.exe` process
  (`ps -p <pid> -o comm=` on POSIX, `tasklist` on win32) before it is terminated,
  since the pid in a stale pidfile can be recycled by an unrelated process.
- **`qod serve` waits for a routable node** before printing its connect-string
  banner on a restart, instead of handing out strings that briefly fail while a
  respawned node is still warming up.
- **`qod serve`/`qod start` print a non-blocking one-line nudge** when a newer
  release is on PyPI.
- **Lockdown now covers the `qod serve` scheme aliases.** A lockdown-enabled node
  disables local filesystem access for the s3a/r2/gcs/azure/abfss dataPath scheme
  aliases, not just their s3/gs/az canonical forms.
- **`qod serve` notes a `--table` view's mismatched object-store scheme.** When a
  view's glob lives under a different scheme family than the target's own, it gets
  no scoped secret and falls back to the engine's ambient credential chain - now
  flagged instead of silent.
- **`qod serve <target>` provisions into an already-running LOOPBACK manager**
  instead of failing partway through a second JVM boot: it attaches in the
  foreground using the stored or exported admin password (never generating a
  fresh one, since that could not match a manager already up), or refuses with a
  clear message when no password is available. A manager running at a
  non-loopback URL is refused outright rather than attached to, since that is
  almost certainly a `qod login` profile against a remote deployment. `qod serve
  --demo` refuses outright when a manager is already running, since the demo's
  insecure posture must never land on someone else's gateway.
- **On Windows, an interrupted `qod serve`/`qod start` runs the stop sweep**
  before exiting, instead of leaving the shared console's Ctrl-C delivery to the
  child process as the only cleanup. (#100)

### Contributors

Thanks to the external contributors whose work ships in this release (#105 and #109 shipped first in 0.9.3, which has no section of its own):

- [@Shindora](https://github.com/Shindora) (#105, #109)

## 0.9.2

- **`qod serve <target>` takes you from your own data to a queryable gateway
  in one command.** Point it at a `.duckdb` file, a parquet/csv file, a
  directory or glob of them, an `s3://`/`gs://`/`az://` prefix, or nothing at
  all for a fresh empty DuckLake, and it provisions a tenant, database, and
  pool around it, then prints the client connection strings. Every step is
  ensure-semantics (create only what is missing), so a failed or interrupted
  run just resumes on re-run, and `qod serve ./other.duckdb` adds a second
  database beside the first instead of replacing it. Unlike `qod serve
  --demo`, this path is persistent and keeps the normal secure posture: TLS
  on, DB auth on, ACL on by default (overridable, with a loud warning), and a
  random admin password generated on the first run, printed once, and stored
  in the CLI config file (a real `QOD_ADMIN_PASSWORD` still wins); the saved
  CLI profile authenticates `qod sql` as the superuser realm out of the box.
- **The manager can run its control plane on a persistent embedded Postgres**
  (`QOD_PG_EMBEDDED`, single-node only - HA refuses to boot with it set)
  instead of requiring an external Postgres already running, which is what
  lets `qod serve` need nothing but a JVM. It lives at a fixed data
  directory and port (`--pg-port`/`--pg-data-dir` or
  `QOD_PG_EMBEDDED_PORT`/`QOD_PG_EMBEDDED_DATA_DIR`), persists across
  restarts, and is never deleted. `qod status` now live-probes it instead of
  just reading a pidfile.
- **`qod serve --demo` is now the canonical form of the self-contained demo**
  (embedded ephemeral Postgres, seeded TPC-H, deliberately insecure); `qod
  start --demo` still works, as a deprecated alias.
- **`qod database create --kind duckdb-file` defaults `dbName`/`schemaName`**
  to the database's own name and `main`, since neither is a real choice for a
  plain file - the DuckLake vocabulary was pure friction there. Anything the
  caller passes still wins.
- Fixed: `objectStoreSql` was only ever emitted for DuckLake tenant-dbs; every
  kind (including `duckdb-file` and `memory`) now gets its per-database
  `CREATE SECRET` when it carries object-store credentials.
- Fixed: a `memory`-kind tenant-db (loose parquet/csv views, no catalog) can
  now carry an object-store scope, needed for `qod serve` targets that serve
  views over a remote prefix.
- Fixed: pools rehydrated after a manager restart or HA NOTIFY lost their
  resolved federation blob (and, before that fix landed, their tenant-db
  kind); respawned and resumed nodes now boot with their federation ATTACH
  aliases intact.

## 0.8.5

- **The demo starts on arm64 instead of dying on missing Postgres
  binaries.** `qod start --demo` failed on Linux arm64 (Graviton, ARM VMs,
  containers on Apple Silicon) with zonky's `IllegalStateException: Missing
  embedded postgres binaries`. The build declared only `embedded-postgres`,
  whose transitive binary set is amd64 only, and zonky resolves binaries
  strictly from the classpath: its single emulation fallback covers
  Darwin/aarch64 and Windows on ARM, never Linux, so there was nothing left
  to try. The Linux and macOS arm64 binaries are now bundled. That also
  takes Apple Silicon off the Rosetta path, where the demo had been running
  an emulated Postgres behind a WARN the default `QOD_LOG_LEVEL=ERROR`
  hides, and failed outright when Rosetta was not installed. The uber-jar
  grows by about 40 MB.
- **`qod start --demo` no longer trips over the home a crashed run left
  behind.** A demo killed before its teardown (SIGKILL, machine sleep, OOM,
  or a second demo sharing the default `${TMPDIR}/qod-demo`) leaves
  `pg/pgdata` populated, and the next run's `initdb` refuses it with
  `directory "..." exists but is not empty`. That surfaced only as zonky's
  opaque `IllegalStateException: Process [...initdb...] failed`, since
  initdb's stderr goes to an INFO logger the default `QOD_LOG_LEVEL=ERROR`
  swallows, and the failed run's own cleanup then deleted the home, so the
  run after it succeeded and the whole thing looked random. `DemoHome.create`
  now clears the three subdirectories the demo owns (`pg`, `ducklake`,
  `native`, never the caller-supplied root) before creating them. Because
  that clean is destructive it refuses to run while a demo is still live on
  the home, keyed off Postgres's own `postmaster.pid` plus a pid-liveness
  check, and if the clean does not take it fails fast naming the directory
  to remove instead of landing back on the unreadable initdb error. A failed
  embedded-Postgres start now also reports the underlying cause rather than
  the wrapper exception.
- **jsqltranspiler 1.12 and jsqlparser 5.4.2.** The two move in lockstep
  because jsqltranspiler's pom pins the parser version. 1.12 carries the
  upstream fix overriding the `PivotQuery` visit methods that the 5.3 to 5.4
  visitor interface change required; 1.11 was built against 5.3.336 and
  would have run that path on an interface it does not implement.

## 0.8.4

- **The operator skill ships to users instead of living in the source
  tree.** Two install channels: `qod skill install` bundles it in the
  wheel and asks which LLM to install for (Claude Code, GitHub Copilot,
  Gemini CLI; `--platform claude|copilot|gemini|all` skips the prompt,
  `--project` targets the working directory, `--dir` names an exact
  target), and the repo is now a Claude Code plugin marketplace
  (`/plugin marketplace add starlake-ai/quack-on-demand`, then
  `/plugin install quack-on-demand@quack-on-demand`). The skill itself was
  rewritten to be checkout-free: every manager REST curl recipe is now the
  equivalent `qod` command, booting goes through `qod setup/start/status/stop`,
  and repo paths, sbt invocations and raw `qodstate` INSERT advice are gone.
  curl remains only where no CLI equivalent exists (the PyPI version probe,
  SCIM, federation YAML export/import). The operating agent also compares
  `qod --version` against PyPI and asks the user to upgrade when stale,
  never upgrading unprompted.
- **Bare `USE <schema>` now resolves against the tenant database.** On a
  node the DuckLake catalog is attached under the tenant-db name while the
  session's current catalog is the transient memory db, so a client issuing
  `USE star1` got "No catalog + schema named star1 found" even though
  `<dbName>.star1` existed, with no way to learn the physical database name.
  The edge now qualifies a bare one-part `USE x` into `USE <dbName>.x`.
  Two-part `USE a.b`, `USE <dbName>` and `USE memory` pass through
  untouched, so catalog switching still works.
- **Admin UI: the Nodes page shows the last 200 statements** instead of 50.
  The router's ring buffer holds 256 records and the endpoint caps at 500,
  so this is a display change only.
- **Admin UI: the "Starlake" nav entry is now labelled "Workbench".**

## 0.8.3

- **Manager creates the control-plane database at startup.** The boot
  preflight now classifies the initial connect failure: when the server is
  reachable but the control-plane database is missing (SQLState `3D000`), it
  is created through the admin database (`PG_ADMIN_DB`, default `postgres`)
  and boot proceeds, logging `control-plane database '<db>' did not exist;
  created it`. Every other failure (server unreachable, bad credentials)
  still refuses to start with the existing operator message. This removes
  the launchers' `psql` dependency: a fresh install needs only a Postgres
  user with `CREATEDB`. The `psql` preflight arms in `run-jar.sh` and the
  CLI remain as optional fail-fast conveniences.
- **Local rigs: reverted to SeaweedFS as the bundled object store** (the
  0.8.2 RustFS replacement is rolled back); the wrapper-script hardening
  from that work is retained (env precedence, data-path-derived seeding,
  port handling).
- **`qod sql --file` runs a SQL script fail-fast.** Statements split on
  top-level semicolons with full lexical awareness (strings, quoted
  identifiers, comments, dollar-quoting), executed in order; the first
  error aborts with exit 1 naming the statement and its line. `-` reads
  stdin.
- **`NUKE=1` asks for typed confirmation on a terminal.** All four launch
  surfaces (compose wrapper, `run-jar.sh`, the kind rig, `qod start`) now
  require typing the destruction target's name before wiping; non-tty runs
  skip the prompt, so scripts and CI are unchanged. There is deliberately
  no bypass env var.

## 0.8.2

- **`qod setup`: configure `qod start` once.** New CLI command persisting the
  env vars `qod start` reads (Postgres coordinates, admin credentials, API
  key, auth/TLS toggles, arbitrary `QOD_*`/`PROXY_*` via `--set`) into the
  CLI config file under a `[start]` table; guided prompts on a terminal,
  flags/`--set`/`--unset`/`--show` for scripts. A real shell export still
  wins, and `qod start --demo` deliberately ignores the stored config.
  Before saving, connection coordinates are verified (TCP probe, plus a
  `SELECT 1` login check when `psql` is on `PATH`); `--skip-checks` opts out.
- **`qod status`: one glance at what is running.** Manager `/health` and
  `/ready`, FlightSQL edge coordinates with a live port check, local manager
  pids, per-pool healthy/total nodes when logged in, and the stored setup
  summary. Exits 1 when the manager is unreachable, for scripting.
- **Local rigs: SeaweedFS replaced by RustFS** (kind local-stack and docker
  compose). BREAKING (dev rigs): the compose profile is now `rustfs` (was
  `seaweedfs`), data dir `./rustfs` (env `RUSTFS_DIR`), S3 endpoint
  `rustfs:9000`; a stale `seaweedfs` endpoint in `.env` warns instead of
  half-starting. RustFS does not auto-create buckets, so both rigs run a
  one-shot bucket-create step before the stack serves.
- **Compose wrapper hardening.** The wrapper script now honors the repo-wide
  precedence everywhere (process env wins over `.env`, incl. `PG_PORT` and
  profile auto-detection, scheme-tolerant endpoint matching); demo seeding
  derives its DuckLake data path from `QOD_DUCKLAKE_DATA_PATH` exactly as
  the manager does (trailing slashes and nested or local roots included), so
  S3-mode seeding no longer mismatches the catalog; data/cert/store dirs are
  prepared with correct ownership on every run, not only under `NUKE=1`.
- **Fix: demo seeding inside released images.** `scripts/_load-common.sh`
  was never copied into the Docker image after the loader refactor, so
  in-pod `LOAD_TPCH` seeding failed in every released image since; the
  image now ships it.
- **Helm chart published as an OCI artifact.** Every release pushes the
  chart to `oci://ghcr.io/starlake-ai/charts/quack-on-demand`, stamped to
  the release version; the chart's node-pod image now defaults to the
  release `appVersion` instead of `latest-snapshot`, so a versioned chart
  deploys versioned images throughout.

## 0.8.1

- **MCP full admin surface.** The MCP endpoint (`POST /mcp`) now exposes the complete
  admin control plane to agents: tenants, users, groups, roles, memberships, role table
  permissions, column/row policies, pool permissions, pool lifecycle and settings,
  tenant-dbs, maintenance policies, tags (including delete and protect/unprotect),
  restore/undrop, federated sources and secrets, manifest export/import, self-scoped
  PATs, server config, and statement/usage telemetry - 69 new tools (91 registered in
  total) across the identity, access, and platform tiers. This supersedes the
  2026-08-18 deny-list decision: destructive operations are exposed and rely on the
  same server-side guards REST uses (superuser gates, tenant scope checks, self/floor
  guards, mutation gates, audit). `protect_tag` now toggles both directions and
  `delete_tag` is available; PAT tools remain self-scoped (an agent manages only its
  own token subtree). A coverage spec (`McpCoverageSpec`) now fails the build if a
  REST mutation route is added without an MCP tool or an explicit exclusion.
- **SQL admin dialect: audit and history parity with REST.** Admin statements
  executed over FlightSQL (`GRANT`, `CREATE ROLE`, `CREATE USER`, policy DDL,
  ...) now land in statement history and metrics with the SQL redacted, and
  emit the same `AuditActions` events REST already emits for the equivalent
  call - including denials and parse failures, which previously left only a
  WARN log line.
- **Fix: a claim-shaped statement on a non-dialect path could leak a
  password into history.** A statement that *looked* like admin SQL (e.g.
  `CREATE USER ... PASSWORD '...'`) on a path the dialect does not serve -
  MCP, or `QOD_SQL_ADMIN_ENABLED=false` - recorded the raw SQL in statement
  history when denied, and when admitted and forwarded, the node's parser
  error (which quotes the statement, password literal included) was recorded
  in the history error column.
  Both the SQL and the error text are now redacted for claim-shaped
  statements on every path, not just the ones the dialect actually executes.
- **Parser: dollar-quoted and E-string literals now tokenize inside
  expressions.** `$$...$$` and `E'...'` in a row/column policy expression
  used to make `claims()` return false, so the statement fell through to the
  node and failed with a confusing DuckDB parser error instead of an admin
  one. Comments are now rejected everywhere in an expression body instead of
  being accepted in some shapes and not others.
- **`CREATE OR REPLACE ROLE` is now claimed** and answered with a proper
  admin error instead of falling through to a raw DuckDB parser error.
- **`GRANT ... TO USER` on a table grant now gives a targeted error.**
  `GRANT SELECT ON t TO USER alice` used to absorb `USER` as the role name
  and fail with a confusing "unexpected trailing input: 'alice'"; it now
  names the actual problem (roles only, not `USER`/`GROUP`, in the table
  grant arm).
- **New statements:** `SHOW GRANTS FOR USER u` (the user's effective grant
  set, flattened through role and group membership), `ALTER USER u REQUIRE
  PASSWORD CHANGE`, and `ALTER USER u ENABLE` / `DISABLE`.
- **BREAKING (narrow): `POST /api/user/update` with `mustChangePassword` and
  no `password` now succeeds.** It previously returned `400
  invalid_argument`, refusing a flag-only update. Setting
  `mustChangePassword` (or `enabled`) without also sending a new password is
  now a supported, standalone update.

## 0.8.0

- **SQL admin dialect over FlightSQL.** Admin-gated SQL statements sent
  through the FlightSQL edge are now answered directly by the manager and
  never forwarded to a node: `GRANT` / `REVOKE` table ACLs, row and column
  policies (including masking), role/group management and membership,
  `GRANT` / `REVOKE` pool `CONNECT`, and user management (`CREATE USER`,
  `ALTER USER ... PASSWORD`, `DROP USER`). `SHOW` introspection covers roles,
  grants, row/column policies, pool grants, and `SHOW USERS`. Behind
  `QOD_SQL_ADMIN_ENABLED` (default on); excluded from the MCP server, which
  stays REST/CLI-oriented.
- **Fix: mutating SQL admin statements failed through the prepared FlightSQL
  path.** `createPreparedStatement` advertised the generic DML/DDL `Count:
  int64` dataset schema for every claimed admin mutation (`CREATE ROLE`,
  `GRANT`, `CREATE USER`, ...), since they classify as DDL; ADBC/JDBC's strict
  prepare-time schema validation then rejected the real `(status, detail)`
  Execute result, so the dialect could not be driven through its primary
  clients at all. A claimed mutation now advertises the correct `(status,
  detail)` schema at Prepare, still without executing. Also unifies every
  mutation's result to exactly `(status, detail)`: `REVOKE`'s result no longer
  carries a separate `revoked` column - the count now lands in `detail` (e.g.
  `"revoked 2"`).
- **Revoking a personal access token now also kills its live statements.**
  `POST /api/auth/pat/revoke` (and `qod auth pat revoke`) still cascades the
  revocation over the token's whole minted subtree, and now additionally kills
  every in-flight statement issued with any of those tokens: synchronously on
  the replica serving the call, and on the other replicas of an HA cluster via
  a new `qod_pat_kill` LISTEN/NOTIFY channel (best-effort, typically
  milliseconds). Killed statements land in statement history with status
  `killed`; the `AuthPatRevoke` audit event gains `revokedCount` and
  `killedStatements` detail entries. BREAKING (wire shape): the revoke
  endpoint's 200 body was empty and is now
  `{"status":"ok","killedStatements":N}` where N counts the serving replica's
  kills. A failed kill or broadcast never fails the revoke: the tokens are
  already dead and running statements stay bounded by their statement
  timeouts.
- **Fix: a row/column policy predicate carrying a trailing SQL comment could
  silently disable RLS/CLS.** `RowPolicyRewriter` and `ColumnPolicyRewriter`
  splice a validated predicate/transform textually into generated SQL; a
  trailing `-- comment` (or a `/* */` block comment, or a bare `;`) commented
  out the rewriter's own closing parenthesis at splice time, the re-parse
  threw, and the statement was forwarded unfiltered. `RowPredicateValidator`
  and `TransformSqlValidator` now reject any `predicateSql`/`transformSql`
  containing a comment marker or a bare `;` outside string literals at
  create/update time (BEHAVIOR CHANGE: such values now fail policy
  create/update where they previously succeeded and silently broke
  filtering). For rows already stored before this fix, `RowPolicyRewriter`
  gains a `Failed` outcome: a predicate that cannot be applied at rewrite
  time now denies the statement (fail-closed) instead of forwarding it
  unfiltered.

## 0.7.2

- **Security: six SQL-authorization bypasses closed after a deep code review.**
  A whole-codebase review found and this release fixes, each with pinning
  tests: (1) a WITH-prefixed INSERT/UPDATE/DELETE/MERGE could launder a read
  of any table through a CTE named after a granted table - the ACL parser now
  walks statement-level WITH clauses; (2) the row-level-security rewriter
  passed DuckDB `FROM t` shorthand, parenthesized joins, and every
  expression-position subquery (EXISTS / IN / scalar / HAVING) through
  unfiltered - the walk is now depth-complete; (3) WITH-prefixed DML and
  `EXPLAIN ANALYZE <dml>` were classified as reads, skipping the
  protected-write guard, RLS/CLS rewriting, write audit, and writer routing -
  the classifier now resolves the statement's real verb; (4) lockdown pools
  admitted local-file replacement scans through dollar-quoted (`$$...$$`) and
  escape-string (`e'...'`) literals in FROM position - both now deny unless
  provably remote; (5) the login endpoint distinguished "User not found" from
  "Invalid password" in both message and timing, an account-enumeration oracle
  that also enabled targeted lockout denial-of-service - the two failures are
  now indistinguishable on the wire, and raw JDBC error text no longer reaches
  unauthenticated callers; (6) a tenant admin who pointed their tenant's OIDC
  at an IdP they control could mint a token carrying the seeded superuser's
  username and obtain an unrestricted data-plane session bypassing ACL,
  RLS/CLS, and lockdown - a credential validated in a tenant realm can no
  longer bind to a superuser row. Multi-tenant deployments should upgrade.
  Module authors: `PoolSupervisor.authorizeHandshake` gained a defaulted
  parameter (source-compatible, binary-incompatible) - recompile modules
  against this core.

- **SCIM 2.0 provisioning.** `/api/scim/v2/{tenant}` serves RFC 7643/7644
  Users and Groups over the RBAC store for IdP connectors (Okta, Entra):
  CRUD, `eq` filters, pagination, PATCH (active toggle, member ops), and the
  discovery endpoints. `Authorization: Bearer` (static key or PAT) is accepted
  on the SCIM prefix only. The superuser realm is invisible to SCIM.

- **Idle hibernation in core.** A leader-gated sweep
  (`quack-on-demand.hibernation`, `QOD_HIBERNATE_*`) suspends a pool that has
  served no statements for its idle window, with per-pool opt-in via
  `Pool.idleTimeoutSec` (or a manager-wide `defaultIdleMinutes`). Inert on a
  fresh install; the FlightSQL edge still wakes a suspended pool on the first
  statement.

- **Scoped personal access tokens.** A PAT can now carry a restriction
  (pools, statement kinds, row caps, timeout) that attenuates the owner's
  effective set without ever widening it; tokens record their parent chain
  and revocation cascades to children. `qod pat create` grows the matching
  scope flags, the profile UI shows the full scope on hover, and audit
  records resolve PAT bearers to their owning principal.

- **Lockdown pools also deny resource settings.** `SET`/`RESET`/`PRAGMA` on
  `memory_limit`, `max_memory`, `threads`, `worker_threads`, and
  `max_temp_directory_size` are refused for non-superusers on lockdown pools,
  closing a resource-abuse vector (raising memory past the node's spawn-time
  default). Known limitation: the name match is statement-wide, so a
  statement that merely mentions a protected name (a table named `threads`,
  a literal containing `memory_limit`) is over-denied on lockdown pools.

- **RLS: quoted table identifiers no longer bypass row policies.** jsqlparser
  keeps double quotes on quoted identifiers, and the policy match compared
  the quoted form - Power BI-style folded SQL (`"tpch1"."customer"`) escaped
  its row policies entirely (fail-open). Matching now unquotes; the rewritten
  SQL keeps the caller's original quoting.

- **Docs moved to starlake-docs.** The standalone website is retired; the
  README now leads with the zero-commitment demo command.

## 0.7.1

- **Fixed `qod start` printing nothing (0.7.0 regression).** The supervised
  launcher introduced in 0.7.0 relays the manager's output through a pipe, and
  it read that pipe with `read(4096)`, which blocks until 4 KB has accumulated.
  The manager's startup banner is a few hundred bytes, so it stayed buffered
  while the manager sat there serving normally: `uvx qod start` looked hung on a
  blank screen even though `http://localhost:20900` was up. The relay now uses
  `read1`, which hands over whatever has arrived, so output appears as the
  manager emits it. `scripts/run-jar.sh` was never affected (it relays through
  `cat`). Affects 0.7.0 only.

## 0.7.0

- **`qod start` no longer fails when offline.** The manager jar is resolved from
  GitHub Releases on every run, so a machine with no network (a plane, a locked-down
  VPN, `uvx qod start` on a fresh shell) used to hard-fail even with a perfectly
  good jar in the cache. The release lookup now falls back to a cached jar: the
  release this CLI build pins when that one is cached, otherwise the newest cached
  version, naming what it picked and where the cache is. `--version latest` takes
  the same path instead of surfacing a raw connection traceback. An explicit
  `--version X.Y.Z` is still never substituted; when it is neither cached nor
  downloadable the error now lists the versions that are cached. An empty cache
  with no network remains an error. Cache locations (`~/Library/Caches/qod/jars`
  on macOS, `~/.cache/qod/jars` on Linux, `%LOCALAPPDATA%\qod\Cache\jars` on
  Windows, `JAR_CACHE_DIR` to override) are now documented in the install guide.

## 0.6.9

- **Ctrl-C on a foreground launcher now acts as `qod stop`.** Both `qod start`
  (incl. `--demo`) and `scripts/run-jar.sh` supervise the manager JVM instead of
  exec-ing it: Ctrl-C (and `kill`/a closed terminal) triggers the graceful
  teardown - SIGTERM manager + nodes, bounded wait (`FORCE_AFTER`, default 10s),
  SIGKILL sweep - so an interrupted run no longer orphans duckdb node processes
  on ports 21900+. This also fixes a long-standing "Ctrl-C does nothing" bug:
  the JVM tree could flip the terminal into raw mode during boot (ISIG off),
  after which Ctrl-C stopped generating SIGINT entirely; the launchers now route
  the JVM's stdio through pipes so it never holds a terminal fd. The exit code
  is the JVM's own on a normal exit, 130 after an interrupt teardown. Windows
  (`run-jar.ps1` / `qod start` on win32) keeps the previous behavior.

- **Personal access tokens can be deleted.** A revoked or expired PAT stays in
  the listing until its owner discards it: `POST /api/auth/pat/delete`,
  `qod pat delete --id <id>`, or the profile page's Delete button (shown on dead
  rows where live rows show Revoke). Only dead tokens are deletable - a live id
  is refused `400 pat_live` (revoke remains the sole kill switch), and someone
  else's or an unknown id answers `404 not_found` with no existence leak, same
  contract as revoke. Deletion is audited as `auth.pat.delete` and rides the
  same self-scoped session-only surface (and non-admin profile allowlist) as
  the other PAT verbs.

- **Admin UI ergonomics.** The login screen refills the Tenant field from the
  last successful sign-in (stored client-side, saved only on success); the
  tenant filter comboboxes (Usage, Statements, Control Plane, Nodes, Catalog,
  Users) preselect the tenant the session signed in with - deep-link `?tenant=`
  still wins and a system-scope login keeps today's defaults; and the tenant
  detail page's tab order is now Databases, Pools, Maintenance, Auth provider.

- **Metrics for the metadata-filter and protected-write steps.** The FlightSQL
  pipeline now records `metadata_filter_rewrites_total{outcome}` /
  `metadata_filter_duration_seconds` and `protected_write_checks_total{outcome}` /
  `protected_write_check_duration_seconds` (per tenant/pool), so operators can see
  how often statements are filtered or denied by those steps and their latency,
  matching the existing column/row-policy rewrite metrics.

- **Closed a column/row-security bypass (S1).** A user restricted by a column mask
  or row policy could previously launder the unmasked/unfiltered data by wrapping
  the read in a write (`CREATE TABLE ... AS SELECT`, `INSERT ... SELECT`,
  `CREATE VIEW ... AS SELECT`, and via subqueries in `MERGE`/`UPDATE`/`DELETE`),
  because masking/filtering only ran for plain `SELECT`. Such statements are now
  denied when their read side exposes a protected table: any read of a row-policy
  table, and a masked-column read of a CLS table (a write that reads only unmasked
  columns is still allowed, detected by running the write's inner SELECT through the
  real column-policy rewriter; any read the guard cannot isolate fails closed).
  Enforced whenever CLS/RLS enforcement is enabled (independent of `acl.enabled`,
  like the CLS/RLS rewriters themselves); superusers are unaffected.
  Closing this required making the read extractor complete-by-construction, which
  also tightens table-level ACL: a table read previously hidden from the grant check
  inside an `INSERT ... VALUES` subquery, a VALUES-derived FROM table, an expression
  wrapper (`ANY(ARRAY[...])`, `COLLATE`, and the like), or a Select-clause subquery
  (`GROUP BY`, `DISTINCT ON`, `QUALIFY`, named `WINDOW`, `GROUPING SETS`) is now
  grant-checked, so a principal without `RO` on such a table now gets a deny where
  the read used to slip through. Known limitation: a masked column referenced only in
  a `JOIN ON` condition of a write's read side is not detected (an inference-only
  channel, matching the base CLS SELECT path), and write-side row enforcement
  (scoping a policy-holder's own `UPDATE`/`DELETE` on a row-policy table to their
  rows) is a separate open follow-up, not part of this fix.

- **Filtered metadata.** Any authenticated principal can read the session database's
  `information_schema` (schemata/tables/columns/views) without a grant; result rows are
  filtered to the objects the principal holds at least RO on, so table-level ACL stays
  meaningful (no enumeration of ungranted objects). This also fixes catalog browsing in
  JDBC/ADBC clients: the FlightSQL catalog RPCs (`GetCatalogs` / `GetDbSchemas` /
  `GetTables`, the DBeaver and ADBC table-tree path) run as `information_schema` queries
  under the hood and so came back DENIED for any principal without an explicit grant;
  they now return the grant-scoped tree. Explicit `information_schema` grants keep
  today's unfiltered read; `QOD_ACL_FILTERED_METADATA=false` restores the old
  grant-required posture. Also closed: `DESCRIBE <t>` / `SHOW <t>` / `SHOW COLUMNS FROM
  <t>` previously bypassed the ACL entirely and now require RO on the target (applies
  whenever ACL is on, independent of the new flag); plain `SHOW TABLES` answers the
  filtered listing, and its `FROM`/`IN`/`LIKE` variants are denied while the filter is
  active (query `information_schema.tables` instead). `SHOW ALL TABLES` is unchanged
  (already denied under ACL). The filter is fail-closed: an `information_schema`
  reference in a position it cannot rewrite (ORDER BY, GROUP BY, a window clause) or a
  filterable name merely mentioned in a string literal is denied rather than passed
  through unfiltered.

- **Admin user lock.** The edit-user panel (and `qod user update --no-enabled` / the
  `enabled` field on `user/update`) can lock any account: sign-in is refused, tokens
  stop working, and only an admin can unlock. A superuser may lock any user, a tenant
  admin only their own tenant's users; locking yourself and locking the last enabled
  superuser are refused, and `user/delete` now carries the same two guards, so a
  deployment can never lock or delete itself out entirely. Note: a manager restart
  re-creates a DELETED seeded admin but does NOT unlock a LOCKED one; recovery from a
  lock is another admin, the static API key, or SQL. Any lock/unlock write also resets
  the account-lockout counters, like every other admin write to a user row.

## 0.6.6

_Released 2026-08-18._

- **BREAKING: an unset or empty `QOD_API_KEY` no longer leaves `/api` open.** Every
  non-public `/api` call now requires a session, a personal access token, or the static key;
  a keyless call answers 401 regardless of configuration. Keyless dev scripts must log in via
  `/api/auth/login` (or set `QOD_API_KEY`). Public endpoints (login, password reset, client
  config) are unaffected.
- **MCP server for AI agents.** The manager now serves an MCP (Model Context Protocol)
  endpoint at `POST /mcp` on the REST port (stateless Streamable HTTP, `QOD_MCP_ENABLED`
  default on), so agents like Claude Code can discover schemas, run SQL with full
  RBAC/RLS/CLS enforcement, use DuckLake time travel, and (with an admin credential)
  operate pools and nodes. Data tier: `run_sql` (row-capped via `QOD_MCP_MAX_ROWS`,
  default 500), `list_databases`, `list_tables`, `describe_table`, `table_history`,
  `list_snapshots`, `my_usage`. Admin tier: pool status/scale/suspend/resume, node
  restart/quarantine, active statements + kill, maintenance, tag create/protect
  (protect-only), audit search. Destructive and credential operations are deny-listed
  with no code path from `/mcp`. Auth is a personal access token or the static API key;
  session JWTs are refused.
- **Personal access tokens (PATs).** Long-lived bearer credentials for agents and
  scripts, minted from the profile page (UI), `qod auth pat create|list|revoke` (CLI),
  or `POST /api/auth/pat/*` (REST). Only a SHA-256 hash is stored; the token is shown
  once at mint. A PAT is accepted wherever a session token is, on both `/api` and
  `/mcp`, with exactly its owner's scope (admin PATs manage; `role=user` PATs are
  profile-only). PAT management itself is session-only: a PAT can never mint,
  enumerate, or revoke tokens.

## 0.6.5

_Released 2026-08-17._

- **Security (please upgrade): federated secrets with an external reference are now
  superuser-only.** A federated secret whose `externalRef` uses `env:` / `aws-sm:` /
  `gcp-sm:` / `azure-kv:` / `vault:` is resolved from the MANAGER's own trust domain at node
  spawn (`env:` reads the manager process environment; the KMS prefixes use its ambient
  credentials) and the resolved value is inlined into the tenant's node setup SQL, which the
  tenant can read back. A tenant admin could therefore author `env:QOD_SESSION_JWT_SECRET` on
  their own database, read it out of a node table, and forge a superuser session. Authoring an
  `externalRef` secret over REST/CLI now requires a superuser session
  (`403 superuser_required`); tenant admins keep value-backed (inline) secrets, and
  operator-run bootstrap / manifest imports (already superuser-gated) are unaffected. All
  0.6.x releases carry this; upgrade if tenant admins can manage federation.
- **Pool lifecycle actions moved to the pool detail page.** Scale, a Suspend menu
  (Hibernate / Drain / Kill), and Delete now live in the pool detail header instead of the
  tenant Pools list, which drops its Actions column. Scale keeps its Force option when
  shrinking; Hibernate suspends to zero nodes and auto-wakes on the next query.
- **CLI default profile.** `qod` now remembers a sticky default profile and adds a profiles
  listing, so repeated commands no longer need the connection flags spelled out each time.
- **Lockdown denies direct access to DuckLake buckets.** With node lockdown on, object-store
  access is denied at bucket granularity: the derived deny-set covers each tenant-db's
  DuckLake buckets plus the managed bucket, closing direct bucket reads that prefix rules
  alone did not.
- **Fixes.** The assembly bundles Jakarta Mail's registry files, so SMTP send no longer fails
  on a missing provider registry; the boot sequence defers the mutation-gate read until after
  modules start; `run-jar.sh` sources an untracked `.env.local` for local overrides.
- Project status is now marked Stable (was Beta), and the docs note opt-in active-active HA
  on Kubernetes.

## 0.6.4

- **Account lockout (opt-in).** After a configurable number of failed logins a database
  account locks. `QOD_AUTH_LOCKOUT_ENABLED` (default off) turns it on and
  `QOD_AUTH_LOCKOUT_MAX_FAILURES` (default 10) sets the threshold; enabling it requires an
  SMTP server to be configured (the manager refuses to boot otherwise, naming
  `QOD_SMTP_HOST`). Only users that carry an email are ever locked, so a user with a
  non-email username and no email is never affected. Enforced across REST login, the
  FlightSQL handshake, and the change-password endpoint; a locked login answers
  `401 account_locked`. Lockout does not revoke already-issued sessions.
- **Self-service password reset over email.** New public `POST /api/auth/forgot-password`
  and `POST /api/auth/reset-password` (also `qod auth forgot-password` / `reset-password`)
  let a user reset their own password through a single-use, time-limited link emailed to
  their address. Configure SMTP with `QOD_SMTP_HOST` / `_PORT` / `_USER` / `_PASSWORD` /
  `_FROM` / `_STARTTLS`, and `QOD_PUBLIC_BASE_URL` for the link's origin. The admin UI gains
  a "Forgot password?" link and a reset page. This is the recovery path for a locked
  account.
- **Optional email on database users.** `qodstate_user` gains an `email` column, settable on
  `user/create` and `user/update` (`qod user --email`, admin UI field). When a username is
  itself in email format, it IS the user's email (auto-assigned and immutable); setting a
  different email returns `400 invalid_email`. Existing email-format usernames are backfilled.
- **Operator notes.** Enabling lockout requires `QOD_SMTP_HOST` and `QOD_PUBLIC_BASE_URL`.
  A locked superuser recovers by restarting the manager (the admin re-seed clears the lock
  and resets to `QOD_ADMIN_PASSWORD`) or via the static `X-API-Key`; set `QOD_ADMIN_USERNAME`
  to a real deliverable address if you want the seeded admin to self-recover by email.

## 0.6.3

- **Security (please upgrade): unauthenticated control-plane bypass fixed.** The REST
  API-key guard matched the raw percent-encoded request path while the router matched the
  decoded one, so a spelling like `GET /%61pi/tenant/list` or `GET ////api/tenant/list`
  (four or more leading slashes) skipped the guard entirely and still reached control-plane
  read AND write endpoints without a key or session. All 0.5.x and 0.6.0-0.6.2 releases
  carry this hole when `QOD_API_KEY` is set. The guard now derives its path from the same
  decoded segments the router uses (leading empties dropped), with regression tests pinning
  both spellings. Deployments exposed beyond localhost should upgrade.
- **Forced password change at next login.** A super or tenant admin can flag a user's
  password as temporary at create or reset time (`mustChangePassword` on `user/create` and
  `user/update`, `--must-change-password` in the CLI, a checkbox in the admin UI). Until the
  user changes it, both the REST login (`401 password_change_required`) and the FlightSQL
  handshake refuse it. A new public pre-session `POST /api/auth/change-password` (also
  `qod auth change-password`) lets the user set a real password: current password is the
  credential, the new one must differ. The database auth queries now MUST project a fourth
  `must_change_password` column - a shorter custom `QOD_AUTH_DB_SYSTEM_QUERY` /
  `QOD_AUTH_DB_TENANT_QUERY` fails at boot with an actionable error.
- **Regular users can sign in to a profile page.** A tenant-scoped `role=user` login now
  mints a profile-only session instead of being refused: the admin console stays admin-only,
  but regular users land on a Profile page where they can change their own password and view
  their own usage and recent statements (`qod profile usage` / `qod profile statements`).
  Non-admin sessions are demoted at the API guard to an exact allowlist (whoami, logout,
  the two profile endpoints); every other endpoint answers `403 admin_required`, and those
  denials are now audited. The system (tenant-less) login and OIDC SSO remain admin-only.

## 0.6.2

- **DuckDB driver + node engine alignment.** duckdb_jdbc bumped 1.5.5.0 to 1.5.5.1
  (driver-only patch: auto-close of the getResultSet result; engine stays 1.5.5). The
  K8s node image now bakes DuckDB CLI 1.5.5 (it had lagged at 1.5.4 through the 1.5.5
  cycle) and the pin-parity spec guards the Dockerfile so a future engine bump that
  misses the node image fails the suite.
- **Node image released in lockstep.** Every release now publishes
  `starlakeai/quack-on-demand-node:<version>` (plus minor/major/latest tags) alongside
  the manager image, built from the release tag. Before this, the node image only ever
  had -SNAPSHOT tags; 0.6.1's node tag was minted retroactively from the
  benchmark-validated snapshot digest. The Helm chart docs now recommend pinning the
  release tag; the default stays latest-snapshot.

## 0.6.1

- **K8s registry-drift hardening.** The pod set and the `qodstate_node` registry now converge
  instead of wedging when they drift (node-group replacement, crash mid-teardown, pool
  delete/recreate): teardown stops are best-effort (a dead pod or apiserver error can no
  longer block row cleanup; the warn names the possibly-leaked pod), reconcile gets real k8s
  liveness via one labeled pod-list per pool (missing pods respawn up to the pool's
  distribution; DEAD rows beyond that distribution are pruned every tick, while a live-pod
  overage is left alone and only logged as a warn - an HA replica with a stale, lagging
  distribution must never stop and delete healthy pods), and `pool/delete` and manifest
  imports sweep DB-side node rows before the pool row (FK RESTRICT kept as the last-line
  invariant). `KubernetesQuackBackend.stop` waits for actual pod deletion (new
  `k8s.stopTimeoutSec` / `QOD_K8S_STOP_TIMEOUT_SEC`, default 60) while `start` retries a
  create that 409s against a Terminating twin, no longer tears down a pre-existing incumbent's
  Service/Secrets on a failed start (the incumbent's token-Secret value is restored too, so
  manager-restart adoption keeps authenticating), and creates the per-node Service idempotently (an
  out-of-band pod death can leave the Service behind; a respawn on the same node id updates it
  in place instead of 409ing). `database/update` rolls now report per-node failures instead of
  aborting with a bodyless 500, and `node/restart` maps backend errors to a structured 502. The
  federation Secret is GC'd even when the pool's last pod is already gone.

## 0.6.0

- **Cache-aware query routing (directory-lite).** Repeat queries over the same tables stick to
  the node that already holds their data on object-store pools, with a load cap bounding skew.
  Each table gets up to three warm "homes" (spread by overflow, invalidated by write epochs);
  routing picks the warmest eligible node and falls back to least-loaded everywhere else.
  New config: routing.cacheAware (QOD_ROUTING_CACHE_AWARE, default true),
  routing.loadCapFactor (QOD_ROUTING_LOAD_CAP_FACTOR, default 2.0). New metrics:
  routing_tables_total, routing_placements_total, routing_decisions_total, routing_load_ratio.
  Setting cacheAware=false instantly reverts routing decisions to least-loaded; the locality
  metrics and their memoized statement parse keep running (they are the milestone-1 baseline
  and are deliberately ungated). Pinned statements (transaction pin or soft preferredNode) are
  labeled pinned-sticky/pinned-move in routing_decisions_total, keeping the overflow-evict-home
  build trigger clean; HA followers clear placement state on peer-driven pool deletes.
- **Docs: HA is documented as supported.** operating/resilience.md now describes the opt-in
  Kubernetes HA mode (advisory-lock singleton duties, per-pool locks, LISTEN/NOTIFY cache
  propagation) instead of calling two managers unsafe, and lists the routing caches among the
  per-manager in-memory state rebuilt from traffic.
- **Two deployment-shaped Grafana dashboards.** grafana-dashboard.json is replaced by
  grafana-dashboard-single.json (one-box docker-compose stack) and grafana-dashboard-k8s.json
  (multi-node / Kubernetes, adds pool occupancy, node health, and the new routing locality row).
  Both gain DuckLake maintenance and CLS/RLS rewrite panels that were never dashboarded before.

## 0.5.3

- **Per-pool node lockdown override.** `qodstate_pool` gains a tri-state
  `lockdown` (`inherit | on | off`, default inherit = the global
  `QOD_NODE_LOCKDOWN` flag), resolved once per pool and enforced by BOTH
  layers (edge screen per statement, engine SQL at node spawn). Superuser-only
  `POST /api/pool/setLockdown` persists the override and restarts the pool's
  nodes; `pool/create` takes a `lockdown` field (superuser-gated when not
  `inherit`) surfaced as `qod pool create --lockdown` and a pool-detail UI
  toggle; manifests export/import the override (and now `suspended` too).
- **libquackwire is vendored in-repo; Maven Central publication retired.**
  The native JNI binaries for all five platforms live in git under
  `libquackwire/binaries/` (with sha256 companions and a VERSION stamp) and
  are packaged straight into the assembly - no classifier jars, no Sonatype,
  no GPG. `scripts/refresh-quackwire-binaries.sh` rebuilds the host platform
  and pulls the rest from CI; releases verify the vendored set instead of
  querying Central. `QOD_WITH_WINDOWS_NATIVE` is retired: `quackwire.dll` is
  bundled automatically whenever it is vendored (it currently is).
- **Tag-driven release workflow; CI is the sole publisher.** Pushing a
  `v<X.Y.Z>` tag cuts the full release from GitHub Actions (jar + sha256,
  GitHub release, PyPI `qod` + `qod-cli` with a version-drift guard,
  multi-arch Docker, Discord announce, next-snapshot bump PR).
  `scripts/release.sh` now only verifies, stamps the release versions, tags,
  and pushes; `release-jar.sh` is retired and `release-docker.sh` is a manual
  fallback.
- **Per-database object-store credentials take effect at runtime.** A tenant-db's
  `objectStore` map now authors a DuckDB secret scoped to that database's
  `dataPath` at node spawn, so each database authenticates its own bucket with
  its own keys alongside the process-global `QOD_S3_*`/`QOD_AZURE_*`/`QOD_GCS_*`
  defaults (DuckDB picks the most specific scope). On Kubernetes the resolved
  SQL lands in a per-node Secret injected via `secretKeyRef`, never inlined in
  the pod spec; REST responses redact the secret keys; semicolons are rejected
  in credential values; editing `objectStore` restarts the database's nodes so
  rotation applies immediately.
- **Operator security hardening.** `QOD_NODE_LOCKDOWN=true` adds a two-layer
  lockdown (edge denial of ATTACH/INSTALL/protected SET/local-file read
  functions for tenant sessions + engine value-sets before `quack_serve`);
  spawned K8s node pods get non-root / seccomp / read-only-rootfs security
  defaults; an opt-in helm NetworkPolicy (default-deny node + manager
  policies); and cached catalog readers are evicted after idle to bound
  Postgres connections. See the new operator hardening guide.
- **DuckDB upgraded 1.5.4 -> 1.5.5** across every pinned layer: libquackwire
  rebuilt against libduckdb 1.5.5 (`1.5.5-7e80f7ffcc98-1`, duckdb-quack
  submodule at the v1.5-variegata head - brings fetch-batch pushdown fixes,
  catalog fetch truncation fix, INSERT RETURNING rejection, and secret-sourced
  quack_serve tokens), the DuckDB JDBC driver (`1.5.5.0`), and the runtime
  libduckdb / DuckDB CLI fetched by `run-jar.sh` / `run-jar.ps1` and the
  `qod` Python CLI.
- **quackwire macOS CI now links the official libduckdb release zip** instead
  of Homebrew (whose bottle lags DuckDB releases).
- **`QOD_VERSION=BUILD` links the local libquackwire rebuild against the
  pinned libduckdb** from the `.duckdb/<version>` cache (staging the internal
  header tree once per version) instead of the operator's system install.
- **CLI-bundled spawn scripts re-synced** with the canonical ones (they were
  missing the per-db object-store and lockdown blocks, so `qod start` nodes
  silently lacked both).
- **Pin-bump checklist partially automated**: engine verb renames, sched-join
  drift, and launcher-pin drift now fail the suite instead of silently
  misclassifying history.

## 0.5.2

- **`ManagerContext.sessionOf`** module SPI hook for portal-style modules
  (resolve the session behind a request without re-implementing cookie/token
  parsing).
- **`qod start` fixed on Windows.**

(Released 2026-07-20 without a changelog section; reconstructed retroactively.)

## 0.5.1

### Module SPI: mutation gates

- **Modules can now veto resource growth.** The manager module SPI gains
  `MutationGate`: a module contributes gates via
  `ManagerModule.mutationGates`, and the supervisor consults them before
  `createTenantDb`, `createPool`, and pool scaling. A refusing gate surfaces
  as HTTP 429 with code `quota_exceeded` and the gate's reason string in the
  body, so hosted-service modules can enforce per-tenant structure quotas
  (max databases, max pools, max nodes per pool) without any policy living in
  core. Zero-module boots are unchanged: no gates, no new behavior.
- **Operators always pass.** Superuser sessions and static-key callers bypass
  gates entirely, so a broken or overly strict quota policy can never lock
  operators out of provisioning. A gate that throws refuses the mutation
  (fail closed): a broken policy store must not grant unlimited resources.
- **Session scope for modules.** `ManagerContext` gains `scopeOf`, the same
  session-token-to-scope resolver core handlers use for tenant scoping, so
  modules can gate their own endpoints with the manager's session semantics
  instead of reinventing auth.

## 0.5.0

### Scale to zero

- **Pools can now hibernate.** `qodstate_pool.suspended` marks a pool scaled to
  zero WITH its role distribution kept: suspend gracefully drains every node
  (in-flight statements finish) while the DuckLake catalog and data stay
  intact, and the stored distribution is the memory of what to respawn. Wake is
  automatic: the first FlightSQL statement against a suspended pool resumes it
  and the edge holds the query until a node is routable, bounded by
  `PROXY_RESUME_HOLD_TIMEOUT_SEC` (default 60s), then fails retryable ("pool is
  resuming, retry shortly"). No client changes needed; the first query after a
  sleep just looks slow once.
- **Suspend on demand.** `POST /api/pool/suspend` / `POST /api/pool/resume`
  (tenant-scoped, audited as `pool.suspend` / `pool.resume`), a Hibernated
  badge plus Suspend/Wake button in the UI, and `startSuspended` on pool
  create: provision a pool with its catalog initialized but zero nodes until
  first use.
- **Guard rails.** Scaling a suspended pool is rejected with 409
  `pool_suspended` (resume first); stopping a suspended pool zeroes the
  distribution and clears the flag so it genuinely stays down; `disabled`
  still wins over everything and is never auto-woken.
- **Self-healing.** Reconcile skips suspended pools' respawn, heals a crash
  mid-suspend by draining straggler nodes, refreshes pool state under the
  per-pool lock so it can never drain a pool that woke mid-pass, and a failed
  resume is retried by the next reconcile pass. Suspend/resume serialize
  through per-pool advisory locks and propagate across HA replicas.
- **Module events.** `PoolSuspended` / `PoolResumed` manager events (reason
  `rest | query | module`) for hosted-service modules building idle policies
  on the SPI.

### CLI

- **Full REST parity, permanently enforced.** Every manager REST operation is
  now reachable from `qod` with every parameter, and a parity gate keeps it
  that way: the OpenAPI document generated from the endpoint definitions is
  committed as a contract copy (`cli/tests/resources/openapi.yaml`, pinned to
  the code by a build-time freshness check), and the CLI test suite fails
  whenever an operation or parameter lacks a command. Browser-redirect
  endpoints (OIDC / SQL-token flows) are the only exclusions, each justified
  in the test.
- **New commands from the catch-up:** `qod pool suspend`, `qod pool resume`,
  `qod pool status`, `qod catalog tags`, `qod ready`, `--start-suspended` and
  repeatable `--cohort w,r,d` on `qod pool create`, and `--tenant` on
  `qod auth mode`.

### Logging

- **Quiet by default.** One knob, `QOD_LOG_LEVEL` (env var or `-D` system
  property), now drives the whole process and defaults to `ERROR`: a plain
  `qod start` boots silently. Set `QOD_LOG_LEVEL=INFO` for the operational
  boot log (ports, module loads, reconcile) or `DEBUG` for application
  internals; the grpc/netty/Arrow firehoses stay clamped at WARN so DEBUG
  remains usable. Security misconfiguration reports (open REST API without
  `QOD_API_KEY`, dev-default `QOD_SESSION_JWT_SECRET`) are logged at ERROR so
  they survive the quiet default.

- **Operator boot banner.** The manager always prints (stdout, regardless of
  log level) the control-plane Postgres URL it is about to use, refuses to
  start with a clear message when that Postgres is unreachable, and once both
  listeners are up prints a copy-pasteable banner with the REST/UI URL, the
  FlightSQL endpoint, and ready-made JDBC, ADBC, and ODBC connection strings.

### Fixes

- The bundled demo loader script (`_load-common.sh`) is re-synced with the
  canonical copy shipped in `scripts/`.
- Malformed `--cohort` values now fail with a clean usage error instead of a
  traceback.

## 0.4.5

### Distribution

- **The native client degrades gracefully where no libquackwire is bundled.**
  On platforms with no native binary for the running JVM (Windows on ARM64:
  `quackwire.dll` is x86_64-only), the manager now logs a warning and falls
  back to the embedded HTTP client instead of crashing at JNI load. Setting
  `QOD_NATIVE_CLIENT=false` by hand on ARM Windows is no longer needed.

### Catalog

- **Restore / rollback to a snapshot (Spec 04).** `POST /api/catalog/restore` rolls a live
  table back to a prior snapshot (id or tag) as a new forward snapshot: history is preserved
  and the pre-restore state stays queryable. Dry-run returns the exact change summary that
  will be undone; `expectedCurrentSnapshot` turns a concurrent write into a 409 instead of a
  silent overwrite. Surfaced as a Restore action in the snapshot browser and the table
  history timeline, and as `qod catalog restore`. Requires an ALL grant, or DDL plus RO/RW,
  on the table. Time-travel `AT (VERSION => n)` clauses are now stripped before ACL parsing,
  so grant-holding (non-superuser) principals can run time-travel statements at all surfaces.

---

## 0.4.4

### Distribution

- **`qod` installs on Windows on ARM.** `adbc-driver-flightsql` and `pyarrow`
  ship no Windows ARM64 wheels, and their sdist builds fail, which broke
  `uvx qod` entirely on that platform. The dependencies are now skipped there
  via environment markers; the launcher, REST commands, and `qod start
  --demo` are unaffected, and `qod sql` explains the limitation instead of
  crashing.

---

## 0.4.3

### Distribution

- **Windows on ARM: DuckDB provisioning works.** The launcher now maps
  `(win32, arm64)` to DuckDB's native `windows-arm64` CLI and libduckdb
  assets; previously `qod start` on ARM Windows (e.g. Parallels on Apple
  Silicon) failed with "could not provision the duckdb CLI". Note the native
  `quackwire.dll` remains x86_64-only: set `QOD_NATIVE_CLIENT=false` for
  `qod start` on ARM Windows (the demo already forces it).

---

## 0.4.2

### Distribution

- **TLS cert auto-generation no longer requires `openssl`.** The edge now
  generates its self-signed certificate with the JRE's own `keytool` (present
  in every runtime the manager boots on), extracting the key in-process, so
  `qod start` and `qod start --demo` work on stock Windows where `openssl` is
  not on PATH. `openssl` remains as a fallback for JREs without keytool.

---

## 0.4.1

### Release tooling

- **The manager is no longer published to Maven Central.** GitHub Releases is
  the canonical jar channel (sha256-verified by the qod launcher); PyPI and
  Docker Hub are unchanged. libquackwire stays on Maven Central since it is a
  build-time dependency that must resolve anonymously.
- **libquackwire no longer version-bumps on every manager release.** Its
  version now only moves when its inputs change (the DuckDB pin or the native
  source); between changes build.sbt keeps pinning the last released coord,
  and the CI snapshot publisher fails fast if a native change lands without a
  version bump.

---

## 0.4.0

### Distribution

- **BREAKING: `qod demo` is now `qod start --demo`.** The demo is a flag on
  `start` instead of a separate subcommand; behavior is unchanged (embedded
  ephemeral Postgres, seeded TPC-H, RLS/CLS showcase, no external Postgres).
  The jar's `demo` subcommand is untouched, so `docker run ... demo` and
  `java -jar ... demo` work as before.
- **The demo banner prints when the manager is ready, not before boot.** It
  now lands at the end of the boot output with the admin UI logins and
  copy-pastable JDBC / ADBC / ODBC configurations for every seeded credential.
- **The Java runtime download no longer prompts.** When no Java 21+ is found,
  `qod start` announces the Temurin JRE download and proceeds; the now
  purposeless `--yes` / `-y` flag is removed.

---

## 0.3.10

### Distribution

- **`qod demo` / `qod start` now run the latest release by default.** The
  launcher resolves the newest GitHub release on every run instead of pinning
  the jar to the CLI's own version. When the lookup fails (offline), it falls
  back to the manager release stamped into the CLI build from `version.sbt`,
  so a cached jar still boots without network. `--version X.Y.Z` or
  `QOD_VERSION` pin a release as before.

### Release tooling

- The Discord release announce warns instead of failing when CHANGELOG.md has
  no section for the version, posting the repo and release-notes links only.
- Fixed a multi-platform Docker release race: the amd64 and arm64 builds no
  longer share one `node_modules` cache mount (concurrent `npm ci` runs could
  fail with ENOTEMPTY).

---

## 0.3.9

### Security

- **`qod demo` now serves FlightSQL over TLS.** The demo edge keeps TLS on with a
  self-signed certificate auto-generated under the ephemeral demo home (wiped on
  exit). The banner advertises `grpc+tls://` and the connect snippets carry the
  skip-verify knob (`tls_skip_verify` for ADBC, `disableCertificateVerification`
  for JDBC).

### Logging

- **Quiet by default.** Application logs now default to INFO instead of DEBUG.
  Set `QOD_LOG_LEVEL=DEBUG` (env var or `-D` system property) to get debug logs
  back when diagnosing.

### Documentation

- The self-contained demo moved to the top of the Quickstart, now with the admin
  console logins and ready-to-paste JDBC / ADBC / ODBC connection strings for
  every seeded user. The native `qod start` path is presented before Docker
  Compose.

---

## 0.3.8

### Distribution

- **One-command evaluation: `uvx qod demo`.** The Python CLI is now the launcher: it downloads
  the release jar from GitHub Releases (verified against the new `.sha256` release asset),
  auto-provisions a cached Temurin 21 JRE when no Java 21+ is present, self-installs the
  ABI-pinned DuckDB (CLI + libduckdb), bundles the node spawn scripts, and execs the jar with
  the right flags. Works the same on macOS, Linux, and Windows.
- **`qod demo` (jar subcommand).** A fully self-contained demo: embedded ephemeral Postgres,
  seeded minimal TPC-H, row/column security showcase (analyst sees masked `c_phone` and
  BUILDING-segment rows only), all state deleted on Ctrl-C.
- **`qod start` / `qod stop`.** Run a real manager against your own Postgres with no checkout,
  at env-var parity with `scripts/run-jar.sh`: `QOD_VERSION`, `JAVA_BIN`, `JAVA_OPTS`,
  `JAR_CACHE_DIR`, `DUCKDB_VERSION`, `DUCKDB_CACHE_DIR`, the `LOAD_TPCH` / `LOAD_TPCDS` /
  `LOAD_SSB` / `LOAD_TPC` background seeders, `DEMO=full|minimal`, and `NUKE=1`. `qod stop`
  discovers by port and tears down manager + nodes (SIGTERM, then SIGKILL).
- **PyPI package renamed to `qod`** (`pip install qod`); `qod-cli` remains as a compatibility
  alias. `scripts/install.sh` offers a curl-to-shell bootstrap (installs uv, then qod).

### Security

- **Row-level and column-level security are no longer experimental and are enabled by default.**
  `quack-on-demand.cls.enabled` and `quack-on-demand.rls.enabled` now default to `true`;
  `QOD_CLS_ENABLED=false` / `QOD_RLS_ENABLED=false` remain available as kill switches.
  With no policies defined the rewriters still short-circuit per statement, so deployments
  without column or row policies see no behavior change.

## 0.3.7

### Catalog

- **Per-table history / audit timeline (EPIC Spec 01).** `GET /api/catalog/tenant/{tenant}/database/{tenantDb}/schemas/{schema}/tables/{table}/history`
  returns the table's DuckLake commit history, newest first, with operation classification
  (create / insert / delete / update / alter / drop / maintenance / unknown), author and commit
  message (P1 stamping), a schema-changed flag, and row/file deltas attributable to the table.
  Keyset pagination (`limit` default 50 max 200, `before`) plus server-side `from` / `to` /
  `operation` / `author` filters. Identity keys on the stable DuckLake `table_id`, so history
  survives renames. New History tab on the catalog table detail page: a filterable timeline,
  a per-commit detail drawer, and deep links to "view table at this snapshot" (AS OF) and
  "compare schema" (two-snapshot diff). Null authors (pre-stamping snapshots) render as
  "unknown". History reads audit as `catalog.history.read` under the existing
  `QOD_AUDIT_CATALOG_READS` knob.
- **Time-travel viewer completed (EPIC Spec 00).** The snapshot browser now shows the author and
  commit message stamped on each snapshot (unstamped rows render "unknown") and can filter the
  timeline to one table. Tables can be viewed as of a timestamp (`asOfTs=<ISO-8601>`, resolved
  nearest-at-or-before and surfaced in the response) in addition to snapshot ids and tags. A new
  row preview (`GET .../tables/{t}/preview`) executes through the same FlightSQL pipeline as data
  traffic: pool ACLs, row-level and column-level policies all apply, reads route only to
  ReadOnly/Dual nodes, and every preview is audited. A two-snapshot schema diff
  (`GET .../tables/{t}/schema-diff?from=&to=`, ids or tag names) reports added, removed, retyped,
  and renullabled columns, rename-proof via table identity. Expired snapshots now return 410 and
  beyond-latest ids 422. The catalog browser endpoints are session-gated (closing the last
  endpoint-signature drift), with optional full read auditing via `QOD_AUDIT_CATALOG_READS`.

### Governance

- **Named and protected snapshot tags with reference pinning (EPIC P2 / Spec 06).** Any DuckLake
  snapshot can carry human-readable tags (`pre-migration`, `2026-Q2-release`) scoped per tenant-db,
  managed from the snapshot browser (chips, create modal, retention-hold toggle, pinned summary) or
  via gated REST endpoints (`POST /api/catalog/tag/create|delete|protect`,
  `GET /api/catalog/tenant/{tenant}/database/{tenantDb}/tags`). A `protected` tag pins its snapshot
  and every referenced file: the new `PinnedSetResolver` is the pin-set the managed-maintenance
  service will consult before expiring anything. The catalog table view accepts `asOfTag=<name>`
  wherever `asOf=<id>` works (both at once is a 400; unknown or dangling tags 404). Tag mutations
  are tenant-scoped, audited (`tag.create`/`tag.delete`, and dedicated `tag.hold.create`/
  `tag.hold.remove` so removing a retention hold is distinctly visible), and tag names can never be
  all digits, so they stay unambiguous next to snapshot ids.

### Security

- **ACL two-part table names are now resolved engine-consistently (attached-catalog aware).**
  Under `QOD_ACL_ENABLED=true`, `schema.table` (e.g. `tpch1.customer`) now resolves against the
  session's default catalog and just works with a matching grant; previously the static validator
  guessed catalog-first and denied it. When the first part names a catalog that may actually be
  attached on the pool's nodes (the tenant-db itself, any federation alias including disabled
  ones, or the DuckDB built-ins `memory`/`system`/`temp`), the statement is denied as ambiguous
  with an actionable message to qualify fully as `catalog.schema.table` - the engine binds such
  names catalog-first, so guessing either way would let a broad in-tenant grant reach a federated
  source without its per-alias grant. Qualification errors in general now fail closed instead of
  silently dropping the offending table from the access set. Operational note: after DELETING a
  federated source, recycle the pool - running nodes keep the catalog attached while the
  ambiguity guard no longer covers it.
- **Manager restarts no longer degrade the session schema context.** `PoolSupervisor` restore now
  preserves each tenant-db's default database/schema when rehydrating pool state, so ACL
  qualification and the RLS/CLS rewriters keep resolving unqualified names correctly after a
  redeploy instead of falling back to `main`.

### Operations

- **"Run maintenance now" works.** Manual and scheduled maintenance runs previously failed
  instantly with `flush: Permanent(java.net.ConnectException)`: the runner sent the chain's first
  statement to the ephemeral maintenance node milliseconds after fork, seconds before its DuckDB
  was listening. The spawn path now gates on TCP readiness with a bounded wait
  (`maintenance.nodeReadyTimeoutSec`, env `QOD_MAINT_NODE_READY_TIMEOUT_SEC`, default 180 to cover
  cold extension installs). The Maintenance panel also gained structured controls: a Refresh
  button on Run history, a scope select (whole database / single table with schema+table inputs),
  and per-operation checkboxes replacing the free-text CSV.
- **Single-instance profile: `DEMO=minimal`.** All three launchers (`run-jar.sh`, `run-jar.ps1`,
  `run-docker-compose.sh`) accept `DEMO=full|minimal` (default `full`). `minimal` bootstraps the
  shape for fronting a single DuckDB instance: one tenant (acme), one pool, one dual node serving
  both reads and writes, from the new bundled `bootstrap-demo-minimal.yaml` (analyst RLS/CLS demo
  included): `NUKE=1 DEMO=minimal LOAD_TPCH=1 ./scripts/run-jar.sh`. Use `full` for the
  multi-tenant, multi-pool, federation demo. The profile is only consulted when a `LOAD_*` flag is
  set and `QOD_BOOTSTRAP_YAML` is unset; bootstrap only imports into a fresh control plane, so
  switch profiles with `NUKE=1`. `DEMO=minimal` with `LOAD_TPCDS` warns and skips the loader (no
  globex tenant in this profile).
- **Managed DuckLake maintenance: auto-compaction, snapshot expiry, cleanup (EPIC Spec 09).**
  A policy-driven background service keeps every DuckLake tenant-db healthy and storage bounded:
  a leader-gated scheduler triggers runs on small-file thresholds and a per-lake cadence
  (default daily 03:00 UTC, staggered), and each run executes the full DuckLake chain (flush,
  expiry, compaction, delete-rewrite, cleanup with a grace window, orphan deletion) on an
  ephemeral dedicated node, never on serving nodes. Retention holds are enforced: expiry always
  uses explicit snapshot versions minus the P2 pin-set, and a fail-safe guard skips cleanup if a
  pinned file ever appears in the deletion schedule. Policies are hierarchical
  (table > schema > tenant-db; retention default 7 days = the time-travel horizon) via
  `POST /api/maintenance/policy/upsert`; run history is the audit trail
  (`GET /api/maintenance/runs`, `maintenance.run` audit entries with bytes reclaimed) and a
  manual `POST /api/maintenance/run` remains as an escape hatch. New Maintenance tab on the
  tenant page; `qod_maint_*` Prometheus metrics; `QOD_MAINT_*` knobs. The
  Postgres-external-catalog cleanup landmine is pinned by an integration test that proves files
  are physically deleted (and that compaction alone reclaims nothing).

### Audit

- **FlightSQL writes stamp DuckLake snapshots with the authenticated principal (EPIC P1).** Every
  INSERT / UPDATE / DELETE / DDL routed through the FlightSQL edge now sets `author =
  tenant:<tenant>/user:<user>` and `commit_message = flightsql <verb>` on the DuckLake snapshot it
  creates. The bracket is a three-PREPARE sequence on one wire connection so the exact DML row count
  is preserved. Stamping is fail-open: a prelude failure lands the write unstamped rather than
  blocking it. Knob: `quack-on-demand.stampWrites` / `QOD_STAMP_WRITES` (default on, native client
  path only). Pre-existing snapshots keep `author: null` (rendered "unknown" in the UI).

## 0.3.6

### Catalog snapshots and time travel

- **DuckLake snapshot browser with AS OF views.** The catalog browser (the standalone `/ui/catalog` page and the inline browser opened from a tenant's Databases tab) gains a per-database **Snapshots** panel: snapshot id, commit time, raw change summary, computed rows and files added or removed, and the affected tables resolved to names, newest first with keyset pagination (`limit` default 200 clamped to 1..1000, `before` cursor; "Load older snapshots" in the UI). New `GET /api/catalog/tenant/{tenant}/database/{tenantDb}/snapshots`; the table endpoint gains an optional `?asOf=<snapshot id>` that re-renders the summary, column list, and parquet files as of that snapshot, and the table detail page gets a snapshot picker, an AS OF banner, and a back-to-current action with the choice encoded in the URL. Visibility predicates match DuckDB's `AT (VERSION => n)` semantics (verified against the engine, including flushed inlined DML whose files are backdated to the logical snapshot); the AS OF row count is computed as data-file rows minus delete-file rows, so it can briefly differ from the stats-based current count on unflushed inlined rows. Unknown snapshot ids and tables that did not yet exist at the snapshot return 404. Like the rest of the catalog browser these are metadata-only Postgres reads: no Quack node round trip, and they work with zero running nodes.

### Admin UI

- **Statements/Usage chart polish and race fixes.** Recharts upgraded to v3. Statements page: a range or filter change now supersedes an in-flight load-more instead of being silently skipped, load-more pages stay inside the window the first page used, and a failed fetch clears stale charts and rows instead of leaving them under the error banner. Usage page: same stale-data clearing, no redundant fetch when switching to a custom range before both dates are picked, and the chart's aggregate bucket is labeled "(other)" so it cannot collide with a tenant named other.
- **pool/list tenant filter fixed for display names.** Tenant admins of a tenant whose display name differs from its id (the demo's own `acme` / "Acme Corporation" included) previously got an empty `/api/pool/list`, which also blanked the pool selects on the Statements and Usage pages. The filter now compares tenant ids.
- **Audit nav dropdown.** The Audit, History, and Usage tabs are grouped under a single "Audit" dropdown menu named Control Plane, Statements, and Usage; page headings follow. Paths are unchanged (`/audit`, `/history`, `/usage`).
- **Admin UI guide refreshed.** `website/docs/operating/admin-ui.md` now covers the full current UI (running-statements kill, quarantine/restart, database edit form, pool scale modal and resource limits, connections recipes, catalog table detail, RBAC scopes, config filter and manifest import flow) with regenerated screenshots.

### Usage and accounting

- **Per-tenant / per-pool / per-user metering with export.** `GET /api/usage` aggregates the daily rollup ledger over a period (defaults to the current calendar month, UTC) grouped by tenant, pool, or user; each group carries totals (`statements`, `errors`, `denied`, `engineMs`) plus per-day sub-totals. New "Usage" admin UI page: month or custom-range picker, stacked per-day bar chart (statements or engine-ms), totals table, client-side CSV export (`tenant,pool,user,statements,errors,denied,engine_ms`). Daily rollups are now retained for `QOD_USAGE_RETENTION_DAYS` (default 400) and purged by the hourly duty. Tenant admins are pinned to their tenant; the JSON API is the integration surface for external billing.

### Audit log

- **Audit filter selects and no-tenant filter.** `GET /api/audit/list` gains `noTenant=true` (superuser: only rows with no tenant scope). BREAKING for API callers: a superuser `?tenant=` filter now returns only that tenant's rows; null-tenant rows are no longer mixed in. New `GET /api/audit/actions` serves the exhaustive action vocabulary from a central registry; the Audit page's tenant and action filters are now selects (tenant options from `/api/tenant/list`, plus a "(no tenant)" option).

- **Persisted, tenant-scoped audit trail.** `QOD_TELEMETRY_STORE=postgres` (the default) records control-plane mutations, auth events (`auth.login`, `auth.login.failure`, `auth.logout`, `auth.revoke`, `auth.api-key.failure`), data-plane ACL denials (`sql.denied`), and data-plane writes (`sql.write`, `sql.ddl`) into a new `qodstate_audit` table. The action taxonomy covers all mutating handlers across tenant, database, pool, user, role, group, membership, node, federation, and manifest surfaces. Detail fields are sanitization-guaranteed at construction time: keys matching `password`, `secret`, `token`, `jwt`, or `credential` are rejected before any write reaches the store. `QOD_TELEMETRY_STORE=none` disables all recording, skips the journal fiber, purge, and rollup duties, and hides the Audit UI page. `GET /api/audit/list` (filters: family, tenant, actor, action, q, from, to, limit up to 500, keyset `before` cursor) is tenant-scoped: superusers see all rows including null-tenant ones; tenant admins see only their tenant. An hourly purge enforces `QOD_AUDIT_RETENTION_DAYS` (default 90). The `EventJournal` routes data-plane events through a bounded async queue (capacity 8192); queue overflow or append failure increments `qod_journal_dropped_total{table}` without blocking the statement hot path. A new **Audit** page in the admin UI (superusers and tenant admins; hidden when telemetry is off) surfaces a filter bar (family toggle, tenant, actor, action, time range), a newest-first table with expandable detail, and keyset load-more pagination.

### Statement history and trends

- **Persisted, tenant-scoped statement history with trend rollups.** `QOD_TELEMETRY_STORE=postgres` (the default) records every FlightSQL statement (including reads, unlike the audit log) into a new `qodstate_stmt_history` table; SQL text is capped at 500 characters. `PREPARE` probe statements are excluded: the matching `EXECUTE` row carries a `prepareMs` field instead. A background rollup job (watermark-based, idempotent, leader-gated in HA mode) aggregates raw rows into a new `qodstate_stmt_rollup` table on a configurable interval (`QOD_ROLLUP_INTERVAL_SEC`, default 300s, with a 60s skew buffer). Hourly rollups (per `tenant+pool`, `percentile_cont` p50/p95/p99, retained for `QOD_HOURLY_ROLLUP_RETENTION_DAYS` default 90) power trend charts; daily rollups (per `tenant+pool+username`, null percentiles) accumulate for the upcoming per-user usage feature whose retention knob ships with it. An outage shorter than the raw retention window (`QOD_STMT_HISTORY_RETENTION_DAYS`, default 7) recomputes cleanly on the next tick; a longer outage permanently loses the truncated rollup range. Raw retention must stay at or above 2 days because the daily recompute rebuilds the watermark's full day. `GET /api/history/statements` (filters: tenant, pool, user, status, q, from, to, limit up to 500, keyset `before` cursor) and `GET /api/history/trends` (granularity: hour or day; tenant, pool, from, to) are both tenant-scoped: superusers see everything, tenant admins see only their tenant. A new **History** page in the admin UI (superusers and tenant admins; hidden when telemetry is off) shows a range picker, three charts (statement volume, latency percentiles on hourly granularity, error rate), and a searchable statement table with keyset load-more pagination. `qod_journal_dropped_total{table="stmt_history"}` counts missed statement rows, which translate directly to undercounted rollup buckets. `QOD_TELEMETRY_STORE=none` disables all recording and hides the History page.

### High availability (opt-in, Kubernetes only)

- **Active-active manager replicas with zero-downtime rollout.** `QOD_HA_ENABLED=true` (helm: `replicaCount > 1`) runs N managers, all serving REST + FlightSQL. One replica holds a Postgres session advisory lock (`HaCoordinator`) and runs the singleton duties (reconcile respawns, bootstrap, DuckLake init, revoked-jti purge); leader duties re-run on promotion. Pool mutations serialize across replicas via per-pool advisory locks (`PoolLocker`); caches propagate via LISTEN/NOTIFY on `qod_topology` / `qod_rbac` / `qod_revocation` (published from every `PoolSupervisor` mutator and manifest import) with a periodic snapshot-refresh fallback and a deletion-aware `restore()`. JWT revocations persist in the new `qodstate_revoked_jti` table (Liquibase changelog `0014`) so a session revoked on one replica is denied on all. `/health` stays liveness-only (503 when Postgres is unreachable); new `/ready` gates readiness on Postgres. Helm wires the env flag, requires a pinned session JWT secret, sets `RollingUpdate maxUnavailable: 0`, adds a PodDisruptionBudget, and couples termination grace to `drainTimeoutSec`. HA off (default) preserves single-manager behavior; HA with the local backend is refused at config load. Documented in the RESILIENCE guide with a kind failover check.

### Security - whole-codebase audit 2026-07-02

The full report lives at `docs/security-audit-2026-07-02.md`; the findings below are fixed.

- **Node-bootstrap SQL injection closed.** `TenantDb.validate` rejects injection metacharacters in `schemaName`, `dbName`, `dataPath`, and the `pg*` connection params (denylist on `pgHost`/`pgUser`/`pgPassword`, numeric `pgPort`) at the control-plane trust boundary, covering both the local and Kubernetes backends; `spawn-quack-node.sh` also quotes SQL identifiers. Manifest import runs the injection-safety subset (`validateSafety`) so DuckLake tenant-dbs that legitimately omit keys merged from the default metastore still import.
- **ACL fails closed on parser blind spots.** `TableExtractor` now reports constructs it cannot map to a grantable table (table functions like `read_parquet`, string-literal file refs, unrecognized FROM-item / statement node types) as `unsupported` markers instead of silently dropping them, and `PostgresAclValidator` denies whenever any are present (unless the principal holds `*.*.*` ALL). Missing walker arms added (parenthesized joins, UPDATE SET-value subqueries, MERGE action subqueries, Json/Signed/Extract wrappers); CTE shadowing only suppresses unqualified names; `EXPLAIN ANALYZE <stmt>` is authorized as the inner statement it executes; `ControlFlow` is now an explicit allowlist so unknown statement types fall through to `ParseError`.
- **RLS/CLS parse failures deny.** `FlightSqlRouter` denies when `RowPolicyRewriter` / `ColumnPolicyRewriter` cannot parse a statement that has policies attached (a parse failure means filtering cannot be verified), and the transient-failure retry resends the fully rewritten (RLS-wrapped) SQL instead of the CLS-only intermediate.
- **Prepared statements peer-bound and re-authorized live.** A prepared-statement handle only executes for the peer that created it (a leaked handle replayed from another connection gets UNAUTHORIZED), and both Execute paths re-read the `EffectiveSet` from the live session at call time instead of replaying the Prepare-time snapshot - a grant revoked mid-session now takes effect on prepared statements exactly as it does on one-shot statements, and a handle whose session has expired resolves to a deny.
- **Cross-tenant RBAC privilege escalation closed.** `addUserRole` / `addUserGroup` / `addGroupRole` enforce that the referenced role/group shares the principal's tenant.
- **Cookie-authenticated sessions are now tenant/superuser-scoped on all
  REST endpoints.** Body-tenant, id-only, and read/superuser-gated endpoints
  previously enforced scope only for the X-API-Key header path; a browser
  session (HttpOnly qod_session cookie, no header) reached the handlers with
  no resolved identity and was admitted. This let a tenant admin mutate other
  tenants' pools, databases, and RBAC objects, reach superuser-only operations
  (manifest export/import, server config), and receive unfiltered cross-tenant
  reads from pool/tenant list and statement history. The worst case was
  manifest import: a cookie-authenticated tenant admin could overwrite the
  entire control plane. All such endpoints now resolve the session cookie into
  the scope check (header still takes precedence). Path/query-tenant endpoints
  were already covered by the perimeter guard.
- **Constant-time API-key compare.** `apiKeyGuard` compared `X-API-Key` with `String.equals`, leaking the key length-by-length via response timing; replaced with `MessageDigest.isEqual`.
- **Internal exception text no longer reaches Flight clients.** Every catch-all INTERNAL arm in `FlightProducerImpl` now logs the full detail server-side against a short random errorId and returns only `internal error (errorId=...)`; raw messages could carry SQL fragments, hostnames, and file paths. Curated `RouterFailure` messages still flow through unchanged.
- **K8s spawn-failure orphans cleaned up.** `start()` deletes the pod, service, and per-pod token Secret when a spawn fails partway, preventing orphan accumulation and a deterministic-nodeId respawn deadlock.

### Observability

- **DuckDB engine metrics per node.** The manager previously collected nothing from inside the DuckDB engine - every per-node signal was derived from wire round-trip latency, so memory pressure and spill-to-disk were invisible until they degraded latency. A new `EngineStats` scrape runs a single round-trip over `duckdb_memory()` and `duckdb_temporary_files()` through the existing `quack_query` wire (no node-side change), piggybacked on every successful health-probe tick; a failed scrape keeps the previous sample and can never flip a node unhealthy. Surfaced in three places: four Prometheus gauges tagged `(tenant, pool, node_id, role)` (`node_duckdb_memory_used_bytes`, `node_duckdb_temp_storage_bytes`, `node_duckdb_spill_files`, `node_duckdb_spill_bytes` - nodes never scraped publish no row rather than a false zero), new Mem / Spill columns plus fleet-total cards on the admin UI's Nodes page (`NodeInfo` gains the four fields), and a "DuckDB Engine" row in the bundled Grafana dashboard. Verified live against a TPC-H load: the buffer-manager gauge tracks query activity and REST, `/metrics`, and the UI agree. Two live-run fixes are folded in: the quack wire's schema-only first Arrow batch is skipped when decoding the scrape result, and `NodeInfo`'s hand-rolled circe codec now carries the new fields (a `NodeInfoCodecSpec` round-trip pins the shape so an added field can no longer silently vanish from `/api/pool/list`).

### Incident response

- **Incident response for administrators:** durable node quarantine/unquarantine (survives restarts, HA-propagated, probe-proof), superuser node restart via the reconcile respawn path, live in-flight statement view on the Nodes page, and best-effort statement kill (stream disconnect locally, qod_kill NOTIFY fan-out across HA replicas). New endpoints: POST /api/node/unquarantine, POST /api/node/restart, GET /api/node/active-statements, POST /api/statement/kill.

### Demo, scripts, and release

- **Releases are announced on Discord #news.** `release-jar.sh` posts the repo link plus the version's changelog section (chunked to Discord's message limit) via the new `scripts/announce-release-discord.sh` right after creating the GitHub release; webhook from `QOD_DISCORD_WEBHOOK_URL` or the untracked `.env`, failures warn without failing the release.
- **SSB star schema seeded via `LOAD_SSB=N`** (bundled into the `LOAD_TPC` shortcut next to TPC-H and TPC-DS). DuckDB has no ssb extension, so `scripts/load-ssb-dbgen.sh` generates TPC-H in-memory and derives the 5 SSB tables (`lineorder`, `customer`, `supplier`, `part`, `dwdate`) per the O'Neil spec mapping; the date dimension is named `dwdate` so the 13 canonical queries run unquoted. Lands in schema `ssb1` of the existing `acme_tpch` tenant-db, wired into all three install paths.
- **kind local stack unbroken + loaders no longer OOM at SF >= 10.** The helm step died with `HELM_EXTRA_ARGS[@]: unbound variable` on bash 3.2 when no TPC seed was requested; the TPC loaders were OOM-killed at SF >= 10 because DuckDB's default memory budget ignores the cgroup limit - a cgroup-aware `memory_limit` (default 40% of the cgroup cap, `MEMORY_LIMIT`-overridable) makes it spill to disk instead.
- **Compose summary crash fixed.** The end-of-script summary still read the removed `_profile_set` array, so under `set -u` every `run-docker-compose.sh` run died after the stack was already up, losing the URL summary and the zero exit code.
- **Release: tag pushed before `gh release create`** (which requires the tag on the remote).

### Kubernetes node pods

- **Kubernetes node-pod sizing and templates.** Pools carry `cpu` and `memory`
  (each applied as request and limit on the quack container, Guaranteed QoS
  when both set) via `POST /api/pool/setResources` and sliders on the pool
  create form and pool detail page (CPU 0.5-128 cores, memory 1-1024 Gi).
  Behind `QOD_POD_TEMPLATE_ENABLED` (default off, superuser only), a pool may
  carry a full Pod-manifest template through `POST /api/pool/setPodTemplate`
  (API-only); the manager overlays the pod identity labels, the quack
  container's env contract, and resources onto it, so sidecars/volumes/affinity
  are expressible while adoption and routing keep working. Applies on next node
  spawn. The local backend ignores these (Kubernetes-only).
- **Manifest round-trips pod sizing and templates.** Manifest export/import now carries per-pool `cpu`, `memory`, and `podTemplateYaml`; previously they were dropped, so a backup/restore silently lost pod sizing and the pod template. Verbatim round-trip (non-secret operator config); the manifest is superuser-only.

### Database configuration

- **Per-database init SQL.** Tenant-dbs carry an `initSql` executed at node boot
  before the quack extension loads, ahead of the pool's own initSql and the
  federation blob, so operators set temp directory, memory limit, or extension
  loads once per database and pools can still override. Field on database create,
  the manifest, and the Databases UI.
  New endpoint POST /api/database/update edits any safe subset of a database
  (metastore, object store, default database/schema, init SQL; name, kind, and
  data path stay immutable) and restarts all the database's nodes when
  node-affecting fields change. The Databases UI opens the editor on name
  click, shows per-database table counts linking into the catalog browser,
  and reports the effective data path for databases inheriting the default.

## 0.3.5

### Connectivity and auth

- **Browser OAuth token page for JDBC / DBeaver.** New guard-exempt `/api/auth/sql-token` start + callback flow on the manager port: the browser is redirected to the edge OIDC provider (endpoints resolved via OIDC discovery, so split-horizon deployments work), logs in, and the callback renders the id token (aud = the edge client id) for pasting into DBeaver's token property. Retires the dormant standalone `:8888` OAuth broker - `OAuthHttpServer`, the `auth.oauth{}` config block, and the `QOD_AUTH_OAUTH_*` env vars are gone; a single `auth.oauthScopes` key remains. State token uses a constant-time HMAC compare. The kind rig's Keycloak realm enables the auth-code flow and derives the token's tenant claim from a per-user attribute instead of hardcoding one.
- **Multi-FETCH Arrow streams no longer corrupt.** `ChainedQuackArrowReader` swapped to a fresh child root on every FETCH round while the Flight stream kept flushing the first (closed) root, so any result spanning more than one PREPARE/FETCH round-trip surfaced client-side as `mismatch number of rows in column: got=0, want=N`. The reader now owns one stable `VectorSchemaRoot` and copies each child batch into it, restoring the ArrowReader contract.

### Pools and supervision

- **Drain / force stop scales the pool to 0 instead of deleting it.** The pool row survives and stays drained across manager restarts. Deletion is now a dedicated path: `POST /api/pool/delete` plus a Delete button in the UI.
- **Periodic reconcile.** `reconcile()` runs on a background fiber every `reconcileIntervalSec` (default 30s, env `QOD_RECONCILE_INTERVAL_SEC`, `0` restores boot-only), so a node that dies while the manager is up is respawned on the next tick. Also fixes a node stuck in "draining" after drain + rescale: the stale `NodeLoadTracker` entry is reset before respawn and removed on drain/delete.

### Examples and docs

- **FlightSQL client examples in four languages** under `examples/`: TypeScript (raw gRPC + apache-arrow, since Node has no first-party driver), Python (ADBC), Java (Flight SQL JDBC), and Rust (arrow-flight over tonic). Each runs single queries and the 22 standard TPC-H queries against a live edge, sharing the `QOD_*` env-var contract. An n8n community node (catalog operations via FlightSQL) was added and then moved to its own repo, as was the Power BI connector.
- **Administration docs section**: onboarding golden paths, access-control, day-2 operations, lifecycle and config playbooks, an overview + task map, and a "Manage by manifest" page with YAML fragments aligned to each playbook. Corrections along the way: state lives in `qodstate_*` tables, the removed `/api/acl/grant` API replaced with real RBAC calls, required `tenantDb` added to pool curls.
- **Connecting guides** for DBeaver and Tableau; README repositioned around the DuckLake serving layer with an honest comparison table and a data-residency diagram; `.env.example` clarifies public vs internal ports.

### Build and release

- **`release.sh` split into resumable per-artifact phases**: a shared `release-lib.sh` plus `release-libquackwire.sh` (native jars to Maven Central), `release-jar.sh` (manager jar, tag, GitHub release), and `release-docker.sh` (multi-arch image), each idempotent so a mid-release failure is resumed by re-running the failed phase.
- **libquackwire CI publishes on manual `workflow_dispatch`** from main, enabling a snapshot re-publish without a code push.
- `run-jar.sh` keeps sbt/JLine from leaving the WSL pty in raw mode; the UI pool Delete button shows only the icon.

## 0.3.4

- **DuckDB upgraded 1.5.3 -> 1.5.4** across every pinned layer: the libquackwire native shim rebuilt against libduckdb 1.5.4 (`1.5.4-40de7badae41-1`, duckdb-quack submodule at the v1.5-variegata tip), the DuckDB JDBC driver (`1.5.4.0`), and the runtime libduckdb / DuckDB CLI fetched by the Dockerfiles and `run-jar.sh`.

## 0.3.3

### Security

- **Row-level security.** Per-role row policies - a boolean SQL predicate authored via REST, the admin UI's Role "Row policy" tab, or a YAML manifest - are enforced on every SELECT before it reaches a Quack node. The gateway rewrites the query to fold the policy predicate into the statement's WHERE so a role only ever sees the rows its predicate admits; superusers bypass, matching the table- and column-level ACLs. New `qodstate_role_row_policy` table (Liquibase changelog `0013`), `RoleRowPolicy` model, an `EffectiveSet` row-policy field, REST + effective-set + manifest plumbing, a demo policy seeded on `acme/analyst`, and an `adbc.sh` query helper to exercise it. Documented in the rbac-model guide.

### Admin-UI authentication (OIDC SSO)

- **OIDC single sign-on for the admin UI.** Provider-agnostic OpenID Connect discovery (Keycloak, Google, Azure, AWS) drives an authorize / callback / end-session flow protected by a signed state token and PKCE. New `OidcSsoService` plus `AuthHandlers.oidcStart/oidcCallback/oidcLogout` (system scope, superuser-only); `auth.management.publicBaseUrl` builds the redirect URIs; `/api/config/client` surfaces `identitySource` + `ssoProviderName` so the UI shows a pure-SSO login branch when `identitySource=oidc`. Open-redirect guard and PKCE-verifier round-trip are test-covered. The Helm chart gains admin-UI OIDC SSO config and a local-stack demo.
- **Per-tenant admin-UI login mode.** `GET /api/auth/mode` resolves the login mode (local password vs OIDC SSO) per tenant via `ManagementAuthModeResolver`; the UI queries it on the login screen so different tenants can present different flows. `mintSessionFor` keys grant derivation on the resolved per-scope mode, and `identitySource` is now a system-scope-only concept.
- **Keycloak split-horizon bearer validation.** A Keycloak issuer override lets a bearer minted against an internal issuer URL validate when discovery advertises a public one. FlightSQL identity now maps from `preferred_username` (not `sub`), and `x-qod-superuser` is accepted as an alias of the superuser flag.

### FlightSQL edge - Power BI / ODBC compatibility

- **Apache Arrow Flight SQL ODBC driver compatibility (Power BI).** Conformance fixes for the Arrow Flight SQL ODBC driver: `GetSchema` for query commands, `parameter_schema` set on Prepare results (empty = 0 params), `FlightSqlServerTransaction=NONE` instead of `TRANSACTION`, R7/R12 conformance, per-RPC auth on `DoGet`, `x-qod-authorization` accepted as an alias for `Authorization`, and `LIKE` (not `=`) for the catalog filter in `getStreamSchemas` / `getStreamTables`. Adds a Power BI connector install/connect guide, the signed `.pqx` + self-signed cert path, and per-provider OAuth (Azure / AWS / Google) docs.
- **Literal DML / DDL over FlightSQL.** `INSERT` / `UPDATE` / `DELETE` and DDL statements execute over the Flight SQL update path; the result advertises a `Count` schema so ADBC accepts the stream.

### Features

- **Per-pool `initSql`.** SQL set on a pool is prepended to the federation blob at node spawn (Liquibase changelog `0011`), so every node in the pool runs operator-supplied setup before serving queries.
- **Remote-access local stack.** `PUBLIC_HOST`, a NodePort on `31338`, and Power BI OAuth wiring let the kind-based local stack be reached from off-box clients.

### Fixes and internals

- **Tenant slug as the single key.** A tenant's slug id is now the one identity key, decoupled from its display name; fixtures and specs realigned.
- **Caches moved to Caffeine.** The RBAC effective-set cache and `GoogleGroupsLookup.groupsCache` migrated from `ConcurrentHashMap` to bounded Caffeine caches.
- **UI clears the prior tenant's data on tenant switch** in the Users screen.
- **`run-docker-compose.sh` made bash 3.2 compatible**; the truncated `scopes` value in the Helm `values-local-stack.yaml` fixed.
- **Release hardening.** `scripts/release.sh` now purges stray Metals Scala-CLI scratch dirs before building (a Scala 3.8 TASTy left under the source tree broke `Compile / doc` during `publishSigned`) and builds the Docker image from the `v<version>` tag rather than the post-release `-SNAPSHOT` working tree.
- Node distribution display uses the user name instead of the node position.

## 0.3.2

### Security

- **RBAC tenant scope on every handler.** Every endpoint in `/api/{user,role,group,membership,pool/permission}/*` now checks the calling session's `manageableTenants` before mutating. Tenant-A admin sessions get `403 tenant_forbidden` on tenant-B resources; missing ids return `404` (no cross-tenant existence leak).
- **Statement-history cross-tenant leak fixed.** `GET /api/node/statements` filters the ring buffer by the session's manageable tenants. Allow-set covers both surrogate id and display-name forms so the filter survives the FlightSQL router recording in either shape.
- **JWT session cookies.** `SessionTokenStore` is now a stateless HS256 JWT signer/verifier; login also sets `qod_session=<jwt>` as `HttpOnly Secure SameSite=Lax`. Sessions survive manager restart when `QOD_SESSION_JWT_SECRET` is pinned, enabling horizontal scale-out. The UI drops the localStorage token path entirely - browsers use the cookie; CLI clients still use `X-API-Key`.
- **Cloud secret resolvers gated.** `secretStore = aws-sm | gcp-sm | azure-kv | vault` is refused at config load (resolvers are stubs). Under `dispatch` mode the stubs stay wired so postgres+env deployments work; the runtime error names the prefix and the supported alternatives. UI dropdown options for stub stores are disabled.
- **FederationBlobBuilder SQL-quote-safe.** Every resolved secret value and the expanded alias are doubled (`'` → `''`) before splicing into the operator template. Apostrophes in passwords no longer break the `ATTACH`.
- **DuckLake ATTACH escape hardened.** Postgres calls in `DuckLakeInitializer` switched to `PreparedStatement` binds; the DuckLake connstring uses a two-layer escape (`libpqValue` inside `duckdbLiteral`) so the bearer password can contain any character.
- **Full 128-bit ids.** Every surrogate id is now `<prefix>-<32 hex>` (`Names.newSurrogateId`) instead of `<prefix>-<8 hex>` (~77K-row collision). Legacy 8-char ids in existing rows continue to match.
- **K8s federation works.** Per-pool `qod-fedsql-${tenant}-${tenantDb}-${pool}` Secret carries `extraSetupSql`; pods reference it via `env.valueFrom.secretKeyRef`. `kubectl describe pod` never shows the credential; etcd doesn't either.
- **K8s node tokens persist across restart.** Per-pod `qod-token-${nodeId}` Secret carries the bearer; `discoverExisting` reads it back, so adopted pods don't 401 on manager restart.
- **REST stubs removed.** `POST /api/node/setRole` and `POST /api/node/restart` were stubs that lied about persisting state. Use `POST /api/pool/scale` or `POST /api/node/quarantine` instead.
- **K8s ServiceAccount can manage Secrets.** The chart's `Role` was granting `pods` + `services` but omitting `secrets`, so `KubernetesQuackBackend.ensureTokenSecret` (mandatory pre-pod step) failed with `403 forbidden` and the manager `CrashLoopBackOff`-ed on every fresh helm install.
- **`whoami` error codes differentiated.** A failed lookup used to surface as `{"error":"expired"}` for six different conditions (no token, malformed JWT, signature mismatch from a rotated secret, missing jti, exp past, jti revoked). New `SessionTokenStore.LookupResult` ADT maps each cause to a distinct response code (`no_session` / `invalid` / `expired` / `revoked`), so operators reading the network tab can tell "secret rotated on helm upgrade" apart from "session timed out".
- **Cookie `Secure` flag auto-derives from request scheme.** `sessionCookieSecure` defaults to `auto` (was `true`): the handler reads `X-Forwarded-Proto` per request - `https` → `Secure`, `http`/absent → not `Secure`. `run-jar.sh` on plaintext HTTP no longer drops the `Set-Cookie` response, while helm behind a TLS-terminating ingress keeps `Secure=true` automatically. `QOD_SESSION_COOKIE_SECURE=true|false` still forces either value for misconfigured proxies that strip the header.
- **Column-level security.** Per-role, per-column policies (action: `deny` or `mask`) authored via REST, admin UI, or YAML manifest. The gateway rewrites SELECTs before they reach a Quack node: every covered column reference (in projection, WHERE, HAVING, subqueries, CTE bodies, UNION arms) is replaced with the operator-authored transform expression; `SELECT *` is expanded against the DuckLake column catalog and masked in place; a `deny` match short-circuits the query with a 403-style error. Transform SQL is strict-containment-validated at write time (must be one scalar expression referencing only the protected column; subqueries, denylisted functions like `read_parquet`, `attach`, `pragma_*`, and references to other columns are rejected). Superusers bypass, matching the existing table-level ACL. New `qodstate_role_column_policy` table; new `EffectiveSet.columnPolicies` field; three Micrometer metrics (`column_policy_rewrites_total`, `column_policy_catalog_lookups_total`, `column_policy_rewrite_duration_seconds`); ~25 new tests across `TransformSqlValidatorSpec`, `ColumnPolicyRewriterSpec`, `RoleColumnPolicyStoreSpec`, `RoleColumnPolicyHandlersSpec`, `ManifestColumnPolicyRoundTripSpec`; new admin UI tab "Column policies" on the Role detail page; manifest YAML round-trip with example policy seeded in `bootstrap-demo.yaml`.

### Performance

- **HikariCP on the control-plane store.** `PostgresControlPlaneStore` and `UserStore` use HikariCP (sizes 20 and 10). Handshake path went from 5 fresh TCP+TLS+auth handshakes per request to 5 borrow-from-idle.
- **EffectiveSet cache.** 60s TTL `ConcurrentHashMap` keyed by `(userId, jwtRolesHash, jwtGroupsHash)`; invalidated from every RBAC mutator + `restore()`. Collapses N FlightSQL handshakes for the same user into 1.
- **Manifest export/import.** Single `store.snapshot()` + name→entity index maps replaced N+1 list calls per tenant/user/role.
- **`unsafeRunSync` in `PoolSupervisor.createPool`** removed (proper `flatMap` composition).
- **K8s `waitReady`** switched from a `Thread.sleep(500)` busy-poll to fabric8's `waitUntilCondition` watch - ~120 fewer API-server calls per 60s pod startup.
- **`DuckLakeCatalogReader` evicted** on tenant-db delete: the per-tenant-db Hikari pool is closed promptly. Stale-credential foot-gun closed.
- **Sessions auto-expire.** Initial sliding-window idle TTL on `SessionTokenStore` (superseded by the stateless JWT exp).
- **FlightSQL Prepare cheaper + co-located with Execute.** ADBC `cur.execute()` was hitting the backend twice (Prepare ran the full SQL to read the result schema, Execute ran it again to stream rows), routed independently so the two halves could land on different nodes. Prepare now classifies the SQL through `PrepareStrategy`: DML/DDL skip the node entirely (also fixing a latent double-INSERT hazard), wrappable SELECTs send a `LIMIT-0` subquery probe whose schema feeds `dataset_schema` in milliseconds, and the rest fall back to today's path. The Execute then soft-pins to the node that served Prepare so DuckDB's per-process caches stay warm.
- **Prepare + Execute merged into one UI history row.** The `LIMIT-0` probe no longer records a separate row; the matching Execute carries the probe duration as `prepareDurationMs` and the UI renders it as subtext (`57 ms / prep 28 ms`) under the Execute duration.

### Demo, loaders, and bare-jar UX

- **`LOAD_TPC=N` split into `LOAD_TPCH=N` + `LOAD_TPCDS=N`.** Each benchmark is now opt-in at its own scale factor across `run-jar.sh`, `run-docker-compose.sh`, and the kind-based `run-local-stack-k8s.sh`. `LOAD_TPC=N` stays as a legacy shortcut for both (explicit per-bench vars override it). The Compose + k8s launchers also stop pre-creating Postgres databases that won't be seeded. Fixes a real k8s bug where the chart README already advertised `LOAD_TPCH=1` but the launcher script only honored `LOAD_TPC`, so users following the README got nothing seeded.
- **TPC-DS workload in the bundled load tester.** `tpch-load-test.py` gains `--workload tpcds` (or `LT_WORKLOAD=tpcds`); the runner cycles 7 curated queries (Q3, Q7, Q19, Q42, Q52, Q55, Q98) covering per-group aggregation, multi-way joins, top-N, and a window function. Default schema auto-picks `tpcds1` to match `scripts/load-tpcds-dbgen.sh`. The existing TPC-H mix stays the default.
- **DuckDB CLI + `libduckdb` self-installed by `run-jar.sh`.** First boot fetches both into `$REPO_DIR/.duckdb/<version>/{bin,lib}` at the ABI libquackwire links against (pinned via `DUCKDB_VERSION`, relocatable via `DUCKDB_CACHE_DIR`), prepends them to `$PATH` and `LD_LIBRARY_PATH` / `DYLD_LIBRARY_PATH`, and skips re-downloads on subsequent runs. Mandatory by design: a system duckdb at the wrong ABI crashes the first node spawn with a confusing `UnsatisfiedLinkError`. Air-gapped operators pre-populate the cache directory and the fast path takes over.
- **Loader temp-spill fixed for SF >= 10.** `load-tpch-dbgen.sh` and `load-tpcds-dbgen.sh` now anchor `temp_directory` to an absolute `.tmp/duckdb-{tpch,tpcds}-load/` they pre-create, so DuckDB's spill-to-disk during `dbgen` / `dsdgen` actually lands somewhere writable. Previously the call aborted with `IO Error: Cannot open file ".tmp/duckdb_temp_storage_DEFAULT-1.tmp"` and every subsequent `CREATE TABLE ... AS SELECT FROM memory.main.<t>` failed because the source tables were never populated.
- **Release script attaches a GitHub Release.** `scripts/release.sh` now calls `gh release create v$version --generate-notes` against the tag sbt-release pushed, so the assembly jar lands on the GitHub Releases page alongside the Maven Central artifact.
- **Smoke test rewritten for the live demo bootstrap.** `test-api.sh` was creating a pool under tenant `tpch` (which never existed in the demo bootstrap) and missing the `tenantDb` field added when the pool key became `(tenant, tenantDb, pool)`. It now creates a `smoke` pool under `acme/acme_tpch` (cleaned up at the end), and tolerates 409 on tenant + pool creation so re-runs are safe.

### Cleanup

- **File-state mode dropped** (~250 LOC + ~80 LOC tests): `PostgresStateStore`, `StateStore`/`FileStateStore`, `StoredState`, `StoredPool`, `StoredTenant`. The `stateStorage` / `statePath` config knobs and all 5 `Main.scala` guards are gone. Postgres is the only control-plane store.
- **`ManifestIdentity` + `FederationImportSummary`** dropped (defined, never read).
- **`DbAdmin.dropDatabase` non-FORCE fallback** dropped (PG16 floor - always supported).

## 0.3.1

- Per-pool node placement (cohorts) - a pool can now be defined as a
  list of cohorts. Operators can express
  layouts such as "2 writers on nodes tagged `disktype=ssd` and 1 reader
  + 1 writer on nodes tagged `disktype=hdd`" against a single pool.
- JDK floor raised to 21.

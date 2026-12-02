# quack-on-demand Helm chart

Deploys the [quack-on-demand](https://github.com/starlake-ai/quack-on-demand) manager onto Kubernetes. The manager serves the admin REST/UI on `:20900`, the FlightSQL edge on `:31338` and the native Quack protocol front door on `:9494`, and supervises Quack node pods in the same namespace via its built-in `KubernetesQuackBackend`.

## Prerequisites

- Kubernetes 1.25+
- Helm 3.12+
- An **external Postgres** reachable from the cluster. The manager and the spawned Quack nodes use it for the DuckLake catalog + the `qodstate_*` control-plane tables.

The chart does **not** bundle Postgres. Production deploys should point at a managed Postgres (RDS, Cloud SQL, AlloyDB, Azure Database for PostgreSQL). For local kind testing, see [`local-stack-k8s/`](local-stack-k8s/).

## Quick install

The chart is published as an OCI artifact on every release:

```bash
helm install qod oci://ghcr.io/starlake-ai/charts/quack-on-demand \
  --version <release, e.g. 0.8.1> \
  --set postgres.host=<your-postgres-host> \
  --set postgres.user=<a-non-superuser-role> \
  --set postgres.password=<your-postgres-password> \
  --set admin.password=<the-admin-password>
```

(Exact value keys: see [values.yaml](values.yaml); an external Postgres and an
admin password (`admin.password`, or `admin.existingSecret` in production) are
required, and the chart refuses to render without them.) You can also install
from a checkout:

### Local kind cluster (recommended for first-run)

The bundled `run-local-stack-k8s.sh` script handles everything: creates a kind cluster, applies an in-cluster Postgres + SeaweedFS, then `helm install`s the chart wired against them. Requires `kind`, `kubectl`, `helm`, and `docker`.

```bash
git clone https://github.com/starlake-ai/quack-on-demand
cd quack-on-demand

./deploy/charts/quack-on-demand/local-stack-k8s/run-local-stack-k8s.sh
# NUKE=1            wipe the namespace before reinstalling
# LOAD_TPCH=1       seed TPC-H into acme/acme_tpch at SF=1
# LOAD_TPCDS=1      seed TPC-DS into globex/globex_tpcds at SF=1
# LOAD_SSB=1        derive the SSB star schema into acme/acme_tpch schema ssb1 at SF=1
# LOAD_TPC=1        legacy shortcut for all three (LOAD_TPCH=1 LOAD_TPCDS=1 LOAD_SSB=1)
# BUILD=1           rebuild the manager + Quack-node images from the tree
```

When the script returns, your `kubectl` context is `kind-qod-test`, the manager is reachable on the cluster IP, and `/health` returns OK. See [`local-stack-k8s/README.md`](local-stack-k8s/README.md) for the full env-var matrix.

### Existing cluster

Point your `kubectl` context at the cluster (and make sure `postgres.host` resolves from inside it), then install from this checkout:

```bash
helm install qod deploy/charts/quack-on-demand \
  --namespace qod --create-namespace \
  --set postgres.host=postgres.example.svc \
  --set postgres.user=qod \
  --set postgres.existingSecret=qod-pg \
  --set admin.existingSecret=qod-admin
```

`qod-admin` is a Secret holding the admin password under the key `adminPassword`
(`admin.existingSecretKey`), for example
`kubectl -n qod create secret generic qod-admin --from-file=adminPassword=./admin-password.txt`.

Or package it locally and host on your own OCI registry:

```bash
helm package deploy/charts/quack-on-demand -d /tmp
helm push /tmp/quack-on-demand-*.tgz oci://your-registry.example.com/charts
```

Every release is published to GHCR as `oci://ghcr.io/starlake-ai/charts/quack-on-demand` (see Quick install above).

## What the chart creates

| Object | Purpose |
|---|---|
| `Deployment` | The manager pod. Default `replicas: 1` (see the Resilience guide at https://starlake-ai.github.io/quack-on-demand/operating/resilience and #11). |
| `Service` (REST) | ClusterIP on `:20900` for `/api`, `/ui`, `/metrics`, and `/data/v1` (the read-only REST data edge) when `dataEdge.enabled`. |
| Container port `internal` | `:20901`, no Service: node pods call the manager pod directly for verdicts. Any pod that reaches it can hold its connection slots, which stops authorization for every tenant, so set `networkPolicy.enabled=true` (off by default), or in a NetworkPolicy of your own open the port to node pods alone. |
| Node pod port `exchange` | Not a chart object: the manager gives every node pod and its Service a second port, the quack port plus one (`:8081`), where the nodes of a pool stream a distributed query's rows to each other. Each stream carries a credential the receiving node's key signs. With `networkPolicy.enabled`, only node pods of the release namespace reach it (the `quackNode.port` plus one). |
| `Service` (FlightSQL) | ClusterIP on `:31338` for the Arrow Flight gRPC edge. |
| `Service` (Quack) | ClusterIP on `:9494` for the native Quack protocol front door, which a DuckDB client `ATTACH`es to (when `quack.enabled`, the default). |
| `ServiceAccount` | Bound to the `Role` below. |
| `Role` + `RoleBinding` | Pods + services CRUD in the manager's own namespace. **Not a `ClusterRole`** - the manager only ever talks to its own namespace. |
| `ConfigMap` | `QOD_*` / `PROXY_*` env-var overrides - everything in `application.conf` that isn't a secret. |
| `Secret` | Chart-managed only when `postgres.password` / `admin.password` are inline. Production deploys should use `existingSecret` references instead. |
| `Ingress` | Optional. HTTP for REST/UI. FlightSQL is gRPC and not handled here - front it with a Gateway / Envoy / Istio. |
| `ServiceMonitor` | Optional, for the Prometheus Operator. |
| `PodDisruptionBudget` | Optional, only created when `replicaCount > 1`. |

## Key values

See [`values.yaml`](values.yaml) for the full list. The most-used:

| Key | Default | Notes |
|---|---|---|
| `image.repository` | `starlakeai/quack-on-demand` | |
| `image.tag` | `""` (uses `Chart.AppVersion`) | |
| `replicaCount` | `1` | Set to 2+ to enable HA mode (`QOD_HA_ENABLED`). Replicas share the session secret the control plane stores; `sessionJwtSecret` / `existingSessionJwtSecret` stay optional. See [guides/RESILIENCE.md](../../../guides/RESILIENCE.md). |
| `sessionJwtSecret` / `existingSessionJwtSecret` | `""` | Optional at any replica count (`QOD_SESSION_JWT_SECRET`). Empty: the first manager generates the secret and stores it in the control-plane database, and every restart and replica reads it. Set one only when another service must verify the sessions; a pre-existing Secret MUST carry the value under the key `sessionJwtSecret`. |
| `postgres.host` | `""` (REQUIRED) | Set to the cluster-reachable Postgres host. |
| `postgres.user` | `""` (REQUIRED) | A dedicated non-superuser role with `CREATEDB` that owns the control-plane database. See [Tenant isolation](#tenant-isolation). |
| `postgres.existingSecret` | `""` | Recommended for prod. Inline `postgres.password` is dev-only. |
| `admin.password` / `admin.existingSecret` | `""` | REQUIRED, one of the two: seeds the superuser(s) on first boot, and nobody can log in without it. Inline `admin.password` is dev-only; in production reference a Secret holding the key `adminPassword`. |
| `flightsql.tls.enabled` | `true` | Manager auto-generates a self-signed cert at boot when no Secret is mounted. |
| `service.flightsql.type` | `ClusterIP` | Override to `LoadBalancer` / `NodePort` to expose externally. |
| `dataEdge.enabled` | `false` | Read-only REST data edge under `/data/v1` on the manager port (`QOD_DATA_EDGE_ENABLED`), plain HTTP like the rest of that port: JSON or CSV, and rows also as streamed Arrow IPC or Parquet. The bearer is a PAT or a JWT of the path tenant's own OIDC provider. Expose it by routing only the `/data/` prefix (a reverse proxy, or `ingress` paths `/data/` with `pathType: Prefix`), never the whole port. A NetworkPolicy cannot tell `/data/` from the admin API on the same port, so in-cluster callers reach both. |
| `dataEdge.trustedProxies` | `""` | CIDRs of the proxies or load balancers in front of the edge (`QOD_DATA_EDGE_TRUSTED_PROXIES`), whose `X-Forwarded-For` keys the failed-authentication throttle. Set it behind any proxy: otherwise every client shares the proxy's address, and one client's bad tokens get all of them `429 too_many_auth_failures` (the manager warns on stderr while it is empty). List only the proxies' own addresses, never a range clients connect from: a client inside a trusted range writes the left-most hop, which is then its key. The manager refuses a /0 range at boot, and the chart refuses to render while `dataEdge.enabled` and `ingress.enabled` are both set and this is empty. |
| `dataEdge.authThrottle.*`, `dataEdge.maxConcurrentPerUser`, `dataEdge.maxOidcVerificationsPerTenant`, `dataEdge.maxConcurrentParquet`, `dataEdge.maxStreamSec`, `dataEdge.corsAllowedOrigins`, `dataEdge.defaultLimit`, `dataEdge.maxRows`, `dataEdge.maxResponseBytes`, `dataEdge.stmtTimeoutSec`, `dataEdge.maxConcurrentRequests` | `""` (the manager's defaults: 20 failures (at most 10000) / 60 s window / 300 s block / 100000 keys, 4 per user, 16 JWT verifications per tenant, 2 Parquet bodies, 600 s, CORS off, 1000 rows by default / 100000 at most / 16 MiB a page, 90 s statement wait, 256 requests at once) | The edge's throttle, caps, page limits, stream deadline and CORS, each rendered as its `QOD_DATA_EDGE_*` variable only when set. Per manager replica. An Ingress or proxy read timeout must allow `maxStreamSec`; with CORS on, the proxy must pass `OPTIONS` preflights. |
| `networkPolicy.enabled` | `false` | Ingress and egress policies for the manager and the node pods. Manager-to-node traffic is opened on `quackNode.port` alone. |
| `quackNode.port` | `8080` | The port node pods and their Services listen on (`QOD_K8S_QUACK_PORT`), and the one port the NetworkPolicies open from the manager to the nodes. From 1 to 65534, as the exchange takes the port above it. |
| `ingress.enabled` | `false` | REST/UI only. The default path `/` exposes the whole manager port (admin API, console, `/mcp`, `/metrics`); for the data edge alone use path `/data/`, `pathType: Prefix`. |
| `serviceMonitor.enabled` | `false` | Set true when you run Prometheus Operator. |
| `metrics.sink` | `prometheus` | One of `prometheus` \| `aws` \| `azure` \| `gcp` \| `none`. |
| `loadTpc.enabled` | `false` | Inject `QOD_BOOTSTRAP_YAML=classpath:bootstrap-demo.yaml` to seed the bundled acme + globex demo manifest on boot. |

## Choosing an auth provider

The chart configures three independent auth axes. All are optional; the
defaults give you database auth everywhere with the seeded admin user.

**1. Admin credentials and sessions** (always on): `admin.username` /
`admin.password` (or `admin.existingSecret`; one of the two is REQUIRED) seed the superuser on first boot only (an existing admin row is never rewritten, so rotating the Secret does not change the password: use `qod auth change-password`, or `qod admin reset-password` with database access; with the default two admin names (`admin@localhost.local,admin`) both share the seeded password, so rotate each with `qod auth change-password --username <name>`, while `qod admin reset-password` resets every configured admin name by default);
`sessionJwtSecret` signs UI sessions and is optional: left empty, the first manager generates the
secret and stores it in the control-plane database (`qodstate_boot_secret`), so sessions survive
restarts and every replica verifies them. Rotate the stored one with
`DELETE FROM qodstate_boot_secret WHERE name = 'session_jwt'` and a restart of every replica (every
session and password-reset link ends).
The chart sets no static API key and refuses a non-empty `apiKey` (an all-empty
block left in an older values file passes): people log in
(`qod login`, the UI), and automation (CI, MCP clients, SCIM connectors) uses
personal access tokens (`qod auth pat create`). Upgrading from a release that set
`apiKey`: mint those tokens first, point the automation at them, then delete
`apiKey` from your values.

**2. FlightSQL data plane** (what SQL clients authenticate against): database
auth (bcrypt rows in `qodstate_user`) is always in the chain. Layer a
Keycloak/OIDC provider on top with:

```yaml
auth:
  keycloak:
    enabled: true
    baseUrl: "http://keycloak:8080"   # in-cluster URL used for JWKS
    realm: "qod"
    clientId: "qod-flightsql"
    existingSecret: "my-kc-secret"    # key: keycloakClientSecret
    # issuer: ""  # set when the browser-facing issuer differs from baseUrl
```

Both providers authenticate the same session; the manager accepts the first
that validates the presented credentials.

**3. Admin UI login** (the `/ui/` console): `auth.management.identitySource`
selects `db` (the default username/password/tenant form) or `oidc` (pure SSO,
provider-agnostic via OIDC Discovery - works with Keycloak, Entra, Google,
Okta, ...):

```yaml
auth:
  management:
    identitySource: "oidc"
    publicBaseUrl: "https://qod.example.com"   # register <this>/api/auth/oidc/callback on the IdP
    oidc:
      issuerUrl: "https://idp.example.com/realms/qod"
      clientId: "qod-console"
      existingSecret: "my-mgmt-oidc-secret"    # key: mgmtOidcClientSecret
```

**Per-tenant SSO is not a chart value.** A tenant's own provider
(`authProvider: db | keycloak | google | azure | aws` plus its `authConfig`)
is set on the tenant at create/update time through the REST API, CLI, or UI,
and falls back to the manager-wide config above when unset. See
`https://docs.starlake.ai/qod/operating/auth-providers` for the full model.

## Quack node image

The chart's `quackNode.image` value points at the DuckDB Quack server image - a **different artifact** from the manager image. The manager spawns one pod per Quack node and references this image in the pod spec.

The default is `starlakeai/quack-on-demand-node:latest-snapshot`, the moving alias the `quack-node-snapshot` GitHub Action publishes on every push to `main` that touches `deploy/docker/quack-node/**`. Since 0.6.1 every release also publishes the node image in lockstep with the manager, so pin the release tag matching your manager version for reproducible deploys:

```bash
helm upgrade qod deploy/charts/quack-on-demand \
  --set quackNode.image=starlakeai/quack-on-demand-node:0.6.1
```

Override only when you need to point at a private registry or a custom build:

```bash
helm upgrade qod deploy/charts/quack-on-demand \
  --set quackNode.image=registry.example.com/quack-on-demand-node:<tag>
```

## Tenant isolation

Each node pod mounts its secrets read-only at `/var/run/qod-secrets` for its whole life: the DuckLake catalog's Postgres password, the encryption key of an encrypted database, the object-store keys and the federation SQL. A DuckLake database created without its own metastore credentials uses `postgres.user` / `postgres.password`, which are also the control plane's login. So whoever reads that file from a node can connect to the control-plane database (every tenant's password hashes, tokens and catalog passwords) and to every other tenant's catalog, including the per-file encryption keys; if `postgres.user` is a Postgres superuser, they also reach the database server itself (`COPY ... TO PROGRAM`, `pg_read_file`).

Two things bound that exposure:

- **Every node enforces.** Non-superuser SQL cannot read a local path outside the tenant's authorized folders (`read_text`, `read_csv`, `glob`...), ATTACH, INSTALL, LOAD or change protected settings, on every pool and whatever the configuration, so a tenant user cannot read the mounted files.
- **`postgres.user` has no default.** Use a dedicated role that is not a Postgres superuser, for example `CREATE ROLE qod LOGIN CREATEDB PASSWORD '...'; CREATE DATABASE qod OWNER qod;`.

QoD superusers are never screened and can always read the files. Isolating each node to its own catalog needs one Postgres role per catalog database, which is not implemented yet.

There is no switch for that enforcement: the former `security.nodeLockdown` and `security.aclEnabled` values are gone (a release still carrying them renders nothing), and a `QOD_NODE_LOCKDOWN` or `QOD_ACL_ENABLED` set through `env` makes the manager refuse to start.

## Node authorization tuning

Set these through `env` (the chart has no dedicated value for them):

| Env | Default | Meaning |
|---|---|---|
| `QOD_AUTHZ_DECIDE_TIMEOUT_MS` | `2000` | How long a node waits for a manager replica's verdict (1 to 60000). The manager forwards it to every node pod; restart the nodes after a change. |
| `QOD_AUTHZ_CACHE_ENTRIES` | `10000` | How many plan verdicts each node caches (0 to 10000000). Forwarded to every node pod like the timeout. |
| `QOD_AUTHZ_HANDLE_CONTEXTS_MAX` | `200000` | How many session handle contexts each manager replica keeps, each for 360 s (at least 1000; a lower value refuses boot). Caps a replica at about this / 360 tenant statements per second. |

The manager refuses to start on a value outside those ranges. Watch `cache_evictions_total{cache="qod_minted_handles"}` and `qod_node_authz_verdict_cache_evictions_total` (exported by the HA leader only) to size them.

## Manager ↔ Quack node TLS

The manager↔node wire is **plain HTTP**: the manager's native Quack client (libquackwire) always speaks `http://<node>/quack`, and the spawn-quack-node.sh script runs `quack_serve()` without TLS. The auth token Quack ships on every request is still required and enforced; only the transport is unencrypted.

Why that is acceptable:
- Intra-namespace traffic. Anyone with pod-network access to your namespace has bigger problems than sniffing this.
- The FlightSQL edge between clients and the manager *does* carry TLS by default (`flightsql.tls.enabled: true`) - that's the surface that crosses trust boundaries.

When you need the wire encrypted (compliance such as SOC2 / HIPAA / PCI), run a service mesh (Istio / Linkerd) that injects mTLS between pods: the spawned nodes are then encrypted transparently, with no chart setting involved. The former `quackNode.tls.enabled` value (which set `QOD_NODE_DISABLE_SSL`) only applied to the embedded fallback client, removed with the DuckDB 2.0 bump.

## Azure Blob with Workload Identity

A data path on Azure Blob / ADLS Gen2 (`az://<container>/<prefix>/` or `abfss://<container>@<account>.dfs.core.windows.net/<prefix>/`) needs no account key on AKS: every node whose database lives there signs it with the service account's Azure identity. The manager signs nothing: its DuckLake init reads and writes no data file.

1. Cluster: OIDC issuer and the workload identity webhook on (`az aks update -g <rg> -n <cluster> --enable-oidc-issuer --enable-workload-identity`).
2. Identity: a user-assigned managed identity with the role `Storage Blob Data Contributor` on a container that holds QoD data only (the identity reaches everything its role covers, not just the data paths).
3. Federated credential: `az identity federated-credential create --name qod --identity-name <identity> -g <rg> --issuer <AKS OIDC issuer URL> --subject system:serviceaccount:<namespace>:<serviceAccount name>`. Nodes run under the manager's service account (`QOD_K8S_SERVICE_ACCOUNT`), so the credential names that account.
4. Values:

```yaml
serviceAccount:
  annotations:          # applied when the chart creates the account (serviceAccount.create)
    azure.workload.identity/client-id: <identity client id>
azure:
  accountName: <storage account>      # required for az://<container>/ paths
  workloadIdentity:
    enabled: true
storage:
  dataPath: az://<container>/<prefix>/
```

With an existing service account (`serviceAccount.create: false`), annotate it yourself.

Node pods whose database signs through the chain carry the label `azure.workload.identity/use: "true"`; the webhook mounts the federated token and sets `AZURE_*`, which the azure extension's credential chain (`azure.credentialChain`, `workload_identity` by default) reads. Other node pods (another store, a database with its own keys) and the manager pod carry no label and do not depend on the webhook. The chain is opt-in: outside this chart, it signs only when `QOD_AZURE_CREDENTIAL_CHAIN` or `QOD_AZURE_ACCOUNT_NAME` is set; with neither, an Azure data path is signed as before (a connection string, a database's own keys, or whatever the node's own init SQL sets up). A `QOD_AZURE_CONNECTION_STRING` in the manager's environment still wins over the identity, and a database with its own `objectStore` keys signs with those. A path whose host names no account (`az://<container>/`, `azure://<container>/`, `abfss://<container>/`) needs `azure.accountName` (`QOD_AZURE_ACCOUNT_NAME`): the chart refuses to render without it, the manager refuses to boot on such a default path, a database on one is refused at create and blocked at boot, and the spawn scripts refuse to start its node.

Known limits:
- Every labelled node shares the identity, and a superuser can use it beyond the data paths with a secret of their own. Scope any Azure secret your own init SQL creates to the paths it serves.
- Settings apply to node pods created after the change: restart the nodes after enabling, changing or disabling them.
- Each statement that opens a data file makes one token request (an Entra round trip; an IMDS call for `managed_identity`; an `az` run for `cli`). The azure extension keeps the credential for one query only (duckdb-azure#154). IMDS allows about 20 requests per second and 5 concurrent per VM.
- A broken identity (no webhook, label or federated credential, a missing role) leaves the node running; a statement reading the data path fails with `Failed to get token from ChainedTokenCredential.` (or a 403 `AuthorizationPermissionMismatch` when the token works but the role is missing). Set `AZURE_LOG_LEVEL=verbose` on a node to see Entra's reason. A `duckdb-file` database attaches its file when the node starts, so a node started with a failing identity serves no catalog until it is restarted.
- A token endpoint that accepts the connection and never answers holds each statement about 4 minutes (4 tries), longer where packets are dropped, and neither an interrupt nor a client timeout ends it on the node. With `networkPolicy.enabled` and a non-empty `networkPolicy.objectStore.cidrs`, allow node pods TCP 443 to the Entra ID authority (`login.microsoftonline.com` on the public cloud) through the list or `extraEgress`.
- Leave `managed_identity` and `default` out of the chain on AKS: both fall back to IMDS and the node pool's identity (`default` whenever workload identity fails). The chart's node NetworkPolicy keeps IMDS closed.
- Short paths always go to `*.core.windows.net`; on another cloud use a fully qualified path.
- Fleet servers (`qod fleet join`): a node gets no `AZURE_*` variable of the server's, so `env` and `workload_identity` find nothing there. `managed_identity` uses the Azure VM's IMDS (not Azure Arc), with its system-assigned identity or its only user-assigned one. `cli` signs with the join user's own `az` login and runs `az` for every statement: for development only.
- Managed storage (`QOD_MANAGED_STORE_*`) stays S3 only; branch files on an Azure data path are not deleted when a branch ends; the demo loaders sign Azure only with `QOD_AZURE_CONNECTION_STRING`.

## Operational notes

- **Replicas** - default 1 (single manager, `Recreate` rollout). Set `replicaCount: 2` or more to enable active-active HA: all replicas serve REST + FlightSQL; one holds the Postgres advisory lock and runs singleton duties (reconcile, bootstrap). Replicas share the session secret stored in the control-plane database; `sessionJwtSecret` or `existingSessionJwtSecret` pins one instead (a pre-existing Secret MUST carry the value under the key `sessionJwtSecret`). See [guides/RESILIENCE.md](../../../guides/RESILIENCE.md). Each replica passes its pod IP (`QOD_POD_IP`, downward API) so its nodes call that replica back for verdicts, on port 20901; leave `env.QOD_INTERNAL_URL` unset (the chart refuses it at any replica count, and `env.QOD_INTERNAL_PORT` too, since its NetworkPolicies and container port are fixed).
- **JVM** - `javaOpts` (default `-XX:MaxRAMPercentage=50 -XX:MaxDirectMemorySize=512m`) is passed as `JAVA_OPTS`; `env.JAVA_OPTS` replaces it. Below a memory limit of 3Gi, set your own: heap, direct memory, metaspace, thread stacks and native libraries must all fit the limit, or the kernel kills the pod.
- **K8s API scope** - manager calls Pod + Service APIs in its own namespace only. Bound by a `Role`. If you need the manager to spawn nodes in a different namespace, override `QOD_K8S_NAMESPACE` and grant the equivalent `Role` there.
- **TLS** - leaving `flightsql.tls.existingSecret` empty makes the manager auto-generate a self-signed cert at boot. Fine for kind. For prod, mount a Secret containing your CA-signed cert chain + key (under any keys; reference them in `flightsql.tls.certKey` / `keyKey`).
- **Probes** - liveness targets `/health` (always 200 while the JVM is alive); readiness targets `/ready` (503 until Postgres is reachable). Readiness gates traffic until Postgres connectivity is confirmed, so a rolling restart doesn't briefly serve requests against an unavailable control plane.
- **drainTimeoutSec** (`QOD_DRAIN_TIMEOUT_SEC`) - default 60 s. Gives in-flight FlightSQL streams a chance to finish before the JVM is killed. `terminationGracePeriodSeconds` is derived as `drainTimeoutSec + 15` (default 75 s).
- **poolDrainTimeoutSec** (`QOD_POOL_DRAIN_TIMEOUT_SEC`) - default 20 s. How long a non-force scale-down, stop, delete or suspend of a pool waits for the draining nodes' in-flight statements (and, except on suspend, native front-door results being fetched and open native transactions) before stopping them anyway. The teardown holds the pool's lock meanwhile and the REST call blocks for it, so keep it below the `qod` CLI's 30 s REST timeout; 0 stops at once.

## Uninstall

```bash
helm uninstall qod --namespace qod
# The Quack node pods the manager spawned outlive the manager. Clean up:
kubectl --namespace qod delete pods,services -l managed-by=quack-on-demand
```
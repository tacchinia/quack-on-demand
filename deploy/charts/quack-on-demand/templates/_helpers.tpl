{{/*
Standard naming helpers, copied from the chart-create scaffolding template.
*/}}

{{- define "qod.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "qod.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- $name := default .Chart.Name .Values.nameOverride -}}
{{- if contains $name .Release.Name -}}
{{- .Release.Name | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name $name | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}
{{- end -}}

{{- define "qod.chart" -}}
{{- printf "%s-%s" .Chart.Name .Chart.Version | replace "+" "_" | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "qod.serviceAccountName" -}}
{{- if .Values.serviceAccount.create -}}
{{- default (include "qod.fullname" .) .Values.serviceAccount.name -}}
{{- else -}}
{{- default "default" .Values.serviceAccount.name -}}
{{- end -}}
{{- end -}}

{{/*
Common labels - applied to every K8s object the chart manages, plus to the
spawned Quack node pods via the manager's `podLabel` config (matches the
label selector used by KubernetesQuackBackend.discoverExisting()).
*/}}
{{- define "qod.labels" -}}
helm.sh/chart: {{ include "qod.chart" . }}
{{ include "qod.selectorLabels" . }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{- define "qod.selectorLabels" -}}
app.kubernetes.io/name: {{ include "qod.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
{{- end -}}

{{/*
Image reference. Tag defaults to .Chart.AppVersion when values.image.tag is
empty so a `helm upgrade` to a new chart version pulls the matching image.
*/}}
{{- define "qod.image" -}}
{{- $tag := default .Chart.AppVersion .Values.image.tag -}}
{{ .Values.image.repository }}:{{ $tag }}
{{- end -}}

{{/*
Resolve the Postgres password secret reference. Returns either the existing
secret name+key the user provided, or the chart-managed one.
*/}}
{{- define "qod.postgresPasswordSecretName" -}}
{{- if .Values.postgres.existingSecret -}}
{{- .Values.postgres.existingSecret -}}
{{- else -}}
{{- include "qod.fullname" . }}-postgres
{{- end -}}
{{- end -}}

{{- define "qod.postgresPasswordSecretKey" -}}
{{- if .Values.postgres.existingSecret -}}
{{- .Values.postgres.existingSecretKey -}}
{{- else -}}
{{- "pgPassword" -}}
{{- end -}}
{{- end -}}

{{- define "qod.adminPasswordSecretName" -}}
{{- if .Values.admin.existingSecret -}}
{{- .Values.admin.existingSecret -}}
{{- else -}}
{{- include "qod.fullname" . }}-admin
{{- end -}}
{{- end -}}

{{- define "qod.adminPasswordSecretKey" -}}
{{- if .Values.admin.existingSecret -}}
{{- .Values.admin.existingSecretKey -}}
{{- else -}}
{{- "adminPassword" -}}
{{- end -}}
{{- end -}}

{{- define "qod.s3SecretName" -}}
{{- if .Values.s3.existingSecret -}}
{{- .Values.s3.existingSecret -}}
{{- else -}}
{{- include "qod.fullname" . }}-s3
{{- end -}}
{{- end -}}

{{- define "qod.s3AccessKeyKey" -}}
{{- if .Values.s3.existingSecret -}}
{{- .Values.s3.existingSecretAccessKeyKey -}}
{{- else -}}
{{- "s3AccessKey" -}}
{{- end -}}
{{- end -}}

{{- define "qod.s3SecretKeyKey" -}}
{{- if .Values.s3.existingSecret -}}
{{- .Values.s3.existingSecretSecretKeyKey -}}
{{- else -}}
{{- "s3SecretKey" -}}
{{- end -}}
{{- end -}}

{{/*
Session JWT secret name; empty when none is configured (the manager then uses
the one stored in its control-plane database).
*/}}
{{- define "qod.sessionJwtSecretName" -}}
{{- if .Values.existingSessionJwtSecret -}}
{{- .Values.existingSessionJwtSecret -}}
{{- else if .Values.sessionJwtSecret -}}
{{- include "qod.fullname" . }}-session-jwt
{{- end -}}
{{- end -}}

{{/*
True when the chart should wire S3 env vars - i.e. the data path is
remote-scheme (s3://, s3a://, r2://) AND credentials are available
(either inline or via existingSecret).
*/}}
{{- define "qod.s3Enabled" -}}
{{- $p := .Values.storage.dataPath -}}
{{- $remote := or (hasPrefix "s3://" $p) (or (hasPrefix "s3a://" $p) (hasPrefix "r2://" $p)) -}}
{{- $hasCreds := or .Values.s3.existingSecret (and .Values.s3.accessKey .Values.s3.secretKey) -}}
{{- if and $remote $hasCreds -}}true{{- end -}}
{{- end -}}

{{/*
Refusals checked on every render (deployment.yaml includes this first):
- The chart passes no static API key any more. A value that carries a key is
  refused: a non-empty apiKey.value or apiKey.existingSecret, or any other
  non-empty apiKey. An all-empty block left in an older values file passes,
  like an empty QOD_API_KEY on the manager.
- An admin password is required: it seeds the admin on first boot, and
  nobody can log in without one.
- env.QOD_POD_IP is the chart's own (downward API): a user value would win
  over it and name another address for the nodes' verdict calls.
- env.QOD_INTERNAL_PORT is the chart's own: the NetworkPolicies and the container port use 20901.
- env.QOD_K8S_QUACK_PORT is the chart's own (quackNode.port): the NetworkPolicies open that port.
- networkPolicy.nodePortRange was removed: it named the local backend's ports, never a node pod's.
- env.QOD_INTERNAL_URL is refused at any replica count: each replica names
  itself through its pod IP, the chart's Service has no verdict port, and one
  shared URL would send every node's verdict calls to a single replica.
*/}}
{{/*
azure.workloadIdentity.enabled as "true" or "", for a bool or a string value
(--set-string and quoted values in values files give strings).
*/}}
{{- define "qod.azureWorkloadIdentity" -}}
{{- with .Values.azure }}{{- with .workloadIdentity }}
{{- if eq (toString .enabled) "true" }}true{{- end }}
{{- end }}{{- end }}
{{- end -}}

{{/*
The credential chain the manager and nodes receive (QOD_AZURE_CREDENTIAL_CHAIN):
azure.credentialChain, else workload_identity when workload identity is on.
*/}}
{{- define "qod.azureChain" -}}
{{- $chain := "" }}{{- with .Values.azure }}{{- $chain = toString (.credentialChain | default "") }}{{- end }}
{{- if and (not $chain) (eq (include "qod.azureWorkloadIdentity" .) "true") }}{{- $chain = "workload_identity" }}{{- end }}
{{- $chain -}}
{{- end -}}

{{/*
The port node pods listen on (quackNode.port, QOD_K8S_QUACK_PORT), also the
one port the NetworkPolicies open from the manager to the nodes. At most 65534, as
the exchange takes the port above it (the manager refuses to boot otherwise).
*/}}
{{- define "qod.nodePort" -}}
{{- $port := .Values.quackNode.port | default 8080 | toString -}}
{{- if not (regexMatch "^[0-9]+$" $port) -}}
{{- fail "quackNode.port must be a port number" -}}
{{- end -}}
{{- if or (lt (atoi $port) 1) (gt (atoi $port) 65534) -}}
{{- fail "quackNode.port must be a port number from 1 to 65534: node pods also serve the exchange on the port above it" -}}
{{- end -}}
{{- $port -}}
{{- end -}}

{{/*
The node pods' exchange port (ExchangePort.of in the manager): their port plus one, where the
nodes of a pool stream a distributed query's rows to each other.
*/}}
{{- define "qod.nodeExchangePort" -}}
{{- add1 (atoi (include "qod.nodePort" .)) -}}
{{- end -}}

{{- define "qod.validateValues" -}}
{{- $azAccount := "" }}{{- with .Values.azure }}{{- $azAccount = toString (.accountName | default "") }}{{- end }}
{{- $azChain := include "qod.azureChain" . }}
{{- $azTok := "(cli|managed_identity|workload_identity|env|default)" }}
{{- if and $azChain (not (regexMatch (printf "^%s(;%s)*$" $azTok $azTok) $azChain)) }}
{{- fail "azure.credentialChain must be ';'-separated tokens of cli, managed_identity, workload_identity, env, default" }}
{{- end }}
{{- if and $azAccount (not (regexMatch "^[a-z0-9]{3,24}$" $azAccount)) }}
{{- fail "azure.accountName must be 3 to 24 lowercase letters or digits" }}
{{- end }}
{{- $dataPath := toString (.Values.storage.dataPath | default "") }}
{{- if and $azChain (not $azAccount) (regexMatch "(?i)^(az|azure|abfss)://[^/.]*(/|$)" $dataPath) }}
{{- fail "storage.dataPath names no storage account while the Azure credential chain is on: set azure.accountName, or use a fully qualified path (az://<account>.blob.core.windows.net/<container>/ or abfss://<container>@<account>.dfs.core.windows.net/)" }}
{{- end }}
{{- with .Values.apiKey }}
{{- $key := . }}
{{- if kindIs "map" $key }}
{{- $key = printf "%s%s" (get $key "value" | default "" | toString | trim) (get $key "existingSecret" | default "" | toString | trim) }}
{{- end }}
{{- if trim (toString $key) }}
{{- fail "apiKey was removed: the manager no longer accepts a static API key; use a personal access token" }}
{{- end }}
{{- end }}
{{- if hasKey (.Values.networkPolicy | default dict) "nodePortRange" }}
{{- fail "networkPolicy.nodePortRange was removed: it named the local backend's node ports, and node pods listen on quackNode.port (default 8080), which the NetworkPolicies now open; remove it, and set quackNode.port if your nodes use another port" }}
{{- end }}
{{- if hasKey (.Values.env | default dict) "QOD_K8S_QUACK_PORT" }}
{{- fail "env.QOD_K8S_QUACK_PORT must stay unset: set quackNode.port, which the NetworkPolicies open too" }}
{{- end }}
{{- if and .Values.dataEdge.enabled .Values.ingress.enabled (not (trim (toString (.Values.dataEdge.trustedProxies | default "")))) }}
{{- fail "dataEdge.trustedProxies is required while dataEdge.enabled and ingress.enabled are both set: behind the Ingress controller every client reaches the data edge from the controller's address, so they would share one failed-authentication throttle key and one client's bad tokens would block them all. Set it to the controller's own addresses (CIDRs, for example the controller pods' range), and have the controller send X-Forwarded-For" }}
{{- end }}
{{- $_ := required "admin.password or admin.existingSecret is required: it seeds the admin on first boot, and nobody can log in without one" (or .Values.admin.existingSecret .Values.admin.password) }}
{{- if hasKey (.Values.env | default dict) "QOD_POD_IP" }}
{{- fail "env.QOD_POD_IP must stay unset: the chart sets it from the downward API (status.podIP), and nodes call the address it names for their verdicts" }}
{{- end }}
{{- if hasKey (.Values.env | default dict) "QOD_INTERNAL_PORT" }}
{{- fail "env.QOD_INTERNAL_PORT must stay unset: the chart's NetworkPolicies and container port use 20901" }}
{{- end }}
{{- if hasKey (.Values.env | default dict) "QOD_INTERNAL_URL" }}
{{- fail "env.QOD_INTERNAL_URL must stay unset: each replica's decide URL comes from its own pod IP (QOD_POD_IP), the chart's Service has no verdict port, and one shared URL would send every node's verdict calls to a single replica" }}
{{- end }}
{{- if .Values.flightsql.tls.existingSecret }}
{{- if not .Values.flightsql.tls.enabled }}
{{- fail "flightsql.tls.existingSecret is set while flightsql.tls.enabled is false: enable TLS or clear existingSecret" }}
{{- end }}
{{- range $k := list "PROXY_TLS_ENABLED" "PROXY_TLS_CERT_CHAIN" "PROXY_TLS_PRIVATE_KEY" "QOD_QUACK_TLS_CERT_CHAIN" "QOD_QUACK_TLS_PRIVATE_KEY" }}
{{- if hasKey ($.Values.env | default dict) $k }}
{{- fail (printf "env.%s must stay unset while flightsql.tls.existingSecret is set: the chart sets it from flightsql.tls" $k) }}
{{- end }}
{{- end }}
{{- end }}
{{- end -}}

{{/*
Where the manager reads the FlightSQL TLS pair mounted from flightsql.tls.existingSecret.
*/}}
{{- define "qod.flightTlsDir" -}}
/etc/qod/flight-tls
{{- end -}}

{{- define "qod.flightTlsCertPath" -}}
{{ include "qod.flightTlsDir" . }}/cert.pem
{{- end -}}

{{- define "qod.flightTlsKeyPath" -}}
{{ include "qod.flightTlsDir" . }}/key.pem
{{- end -}}
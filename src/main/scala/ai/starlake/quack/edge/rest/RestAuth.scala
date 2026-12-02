package ai.starlake.quack.edge.rest

import ai.starlake.quack.ondemand.api.{ExecCaller, ScimEndpoints}
import ai.starlake.quack.ondemand.auth.{PatPrincipal, TokenRestriction}
import ai.starlake.quack.ondemand.state.{PatStore, RbacUser}

import java.nio.charset.StandardCharsets.UTF_8

/** The authenticated principal of one REST data edge request: the owner of a PAT, or the
  * provisioned user a bearer JWT of the path tenant's own OIDC provider names ([[RestOidc]]).
  *
  * `restriction` is the PAT's own scope, and unrestricted for a JWT (an OIDC token carries no QoD
  * scope; the user's grants still apply in full). `patId` is the PAT's id, `None` for a JWT.
  * `jwtRoles`, `jwtGroups` and `jwtClaims` are what the verified JWT said (its own role and group
  * names, never the profile's `role`), empty for a PAT; they reach the handshake through the
  * [[ExecCaller]] exactly as `EdgeHandshake` hands a FlightSQL bearer's.
  */
final case class RestPrincipal(
    user: RbacUser,
    restriction: TokenRestriction,
    patId: Option[String],
    jwtRoles: Set[String] = Set.empty,
    jwtGroups: Set[String] = Set.empty,
    jwtClaims: Map[String, String] = Map.empty
)

object RestPrincipal:

  /** A PAT's owner, with the token's restriction and id; no JWT roles, groups or claims. */
  def of(p: PatPrincipal): RestPrincipal = RestPrincipal(p.user, p.restriction, Some(p.patId))

/** Authentication of the REST data edge: a PAT bearer, or a JWT bearer of the path tenant's own
  * OIDC provider.
  *
  * The edge admits exactly two credential shapes, `Authorization: Bearer qod_pat_...` and
  * `Authorization: Bearer <header>.<payload>.<signature>`, and folds every other outcome into ONE
  * 401 body ([[RestError.Unauthorized]]): a missing header, two `Authorization` headers, `Basic`, a
  * bearer of neither shape, an unknown, revoked or expired token, a disabled owner, a JWT the
  * tenant's own provider does not verify (or that names no provisioned, enabled user of that
  * tenant), and a superuser token. The static `X-API-Key`, a session cookie and `?access_token=`
  * are never read at all, so they fall into the missing-header case. There is no superuser fallback
  * anywhere: a PAT whose owner is tenant-less gets the same 401 as garbage, which is where this
  * edge departs from `McpToolArgs.tenantOf`, and a JWT never binds a tenant-less row.
  *
  * The PAT prefix wins: a bearer starting `qod_pat_` goes to the PAT store and never to a JWT
  * verifier, whatever else it looks like, and a JWT never reaches the PAT store.
  */
object RestAuth:

  /** Longest bearer token read; a longer one is refused before any store call or verifier. */
  val MaxTokenBytes = 8192

  /** This edge's name in the audit origin, statement history, `SessionOpened` and the OPA input's
    * `client.edge`. Not `rest`: that value already means the admin REST API in the audit origin and
    * the branch-creation access probe in the OPA input, and the reserved tool name `rest` on a
    * token's tools axis is a separate namespace.
    */
  val Origin = "rest-data"

  /** The three dot-separated, non-empty base64url segments of a compact JWS. Anything else is never
    * handed to a verifier; an unsigned (`alg=none`) token, whose last segment is empty, does not
    * match, nor does a JWE (five segments).
    */
  private val JwsShape = "[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+".r

  /** A JWT resolver: `(pathTenant, token)` to the principal, the 401, or a 503 that says nothing
    * about the token (its provider could not judge it, [[RestError.AuthUnavailable]], or too many
    * of the tenant's tokens are being verified, [[RestError.AuthBusy]]).
    */
  type OidcResolver = (String, String) => Either[RestError, RestPrincipal]

  /** The JWT resolver of an edge that accepts PATs only. */
  val NoOidc: OidcResolver = (_, _) => Left(RestError.Unauthorized)

  /** Whether the request presents a credential the edge would look up or verify: one
    * `Authorization` header whose bearer is a PAT or shaped like a JWS, within [[MaxTokenBytes]].
    * Anything else (no header, two of them, `Basic`, a bearer of neither shape) is refused by
    * [[authenticate]] without a store call or a verifier, so it is not the load the failed-auth
    * throttle sheds and is never counted against the client: a health probe or a browser that sends
    * no token must not get everyone behind its address blocked.
    */
  def presentsCredential(authorization: List[String]): Boolean =
    authorization match
      case List(header) =>
        ScimEndpoints
          .stripBearer(header)
          .exists(t =>
            t.getBytes(UTF_8).length <= MaxTokenBytes &&
              (t.startsWith(PatStore.TokenPrefix) || JwsShape.matches(t))
          )
      case _ => false

  /** The principal behind the request's `Authorization` values, or 401; or, for a JWT only, the
    * resolver's 503 (never counted by the throttle: [[AuthThrottle.counts]]).
    *
    * `resolvePat` is `PatAuthenticator.resolve` in production: it checks the hash, revocation,
    * expiry and the owner's `enabled` flag, and costs one control-plane lookup, so it only runs on
    * a token that passed every local check. `resolveOidc(pathTenant, token)` is
    * [[RestOidc.resolve]]: it only ever consults `pathTenant`'s own provider, and may block on that
    * provider's key set, so the caller runs this on the blocking pool.
    */
  def authenticate(
      authorization: List[String],
      resolvePat: String => Option[PatPrincipal],
      pathTenant: String = "",
      resolveOidc: OidcResolver = NoOidc
  ): Either[RestError, RestPrincipal] =
    authorization match
      case List(header) =>
        ScimEndpoints
          .stripBearer(header)
          .filter(t => t.getBytes(UTF_8).length <= MaxTokenBytes)
          .toRight(RestError.Unauthorized)
          .flatMap { t =>
            if t.startsWith(PatStore.TokenPrefix) then
              resolvePat(t).map(RestPrincipal.of).toRight(RestError.Unauthorized)
            else if JwsShape.matches(t) then resolveOidc(pathTenant, t)
            else Left(RestError.Unauthorized)
          }
          .filterOrElse(_.user.tenant.isDefined, RestError.Unauthorized)
      case _ => Left(RestError.Unauthorized)

  /** Tenant binding (mirroring `McpToolArgs.tenantOf`) and the tools axis (checked like `McpRoutes`
    * checks every MCP tool). An unknown path tenant gets the same 403 as another tenant's, so a
    * token holder cannot probe which tenants exist. A JWT principal is always of the path tenant
    * (its resolver looks the user up there) and unrestricted, so it passes both.
    */
  def admit(p: RestPrincipal, pathTenant: String): Either[RestError, Unit] =
    val own = p.user.tenant.getOrElse("")
    if pathTenant != own then Left(RestError.Forbidden(s"your token is scoped to tenant '$own'"))
    else if !p.restriction.allowsTool(TokenRestriction.RestTool) then
      Left(
        RestError.Forbidden(s"this token does not allow the '${TokenRestriction.RestTool}' tool")
      )
    else Right(())

  /** The executor caller, built as `McpDataTools.callerFor` builds one for a PAT: the restriction
    * is the token's own, `source` tags audit and `SessionOpened` with [[Origin]] and `edge` tags
    * the OPA input's `client.edge` with it too, a JWT's roles, groups and claims ride along to the
    * handshake, and `superuserAdmissible` is off: a superuser's PAT is refused before this, and a
    * JWT validated by a tenant's provider cannot speak for a tenant-less row, so no REST caller
    * binds one. Never `ExecCaller.unrestricted`, never `ExecCaller.system`.
    *
    * The connection id is stable per PAT (`rest-<patId>`) and per user for a JWT
    * (`rest-oidc-<userId>`), because `executeWith` opens one router session per id. Two JWTs of one
    * user with different roles share that id safely: a router session holds only the pin and
    * transaction state of the connection (`SessionRegistry`), which an edge SELECT never opens, and
    * nothing role-dependent. The effective set is resolved per statement from this caller's own
    * `authzRequest` (the supervisor's cache is keyed by user, roles and groups, the claims applied
    * per request), and the node principal's context, which the session handle digests, is built
    * from that per-statement set, so no statement runs under another token's roles.
    */
  def callerFor(p: RestPrincipal): ExecCaller =
    ExecCaller(
      connectionId = p.patId.fold(s"rest-oidc-${p.user.id}")(id => s"rest-$id"),
      identity = p.user.username,
      restriction = p.restriction,
      patId = p.patId,
      source = Origin,
      edge = Origin,
      jwtRoles = p.jwtRoles,
      jwtGroups = p.jwtGroups,
      jwtClaims = p.jwtClaims,
      superuserAdmissible = false
    )

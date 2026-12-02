package ai.starlake.quack.edge.rest

import ai.starlake.quack.edge.auth.{
  AuthenticatedProfile,
  BearerAuthProvider,
  BearerVerdict,
  IdentityNaming
}
import ai.starlake.quack.ondemand.auth.TokenRestriction
import ai.starlake.quack.ondemand.state.RbacUser
import com.typesafe.scalalogging.LazyLogging

import java.util.concurrent.ConcurrentHashMap

/** Bearer JWTs on the REST data edge, verified ONLY by the path tenant's own OIDC provider.
  *
  *   - The path tenant must be a REGISTERED tenant, named exactly (`tenantId` resolves it, `None`
  *     otherwise), before the provider registry is asked, so an arbitrary path cannot grow the
  *     registry's per-tenant cache or reach a verifier.
  *   - The provider is the tenant's per-tenant authenticator (`TenantOidcRegistry.forTenant`, built
  *     from the tenant's public sign-in fields), so issuer, audience (the tenant's client id),
  *     signature and key set are checked exactly as `OidcBearerAuthenticator` checks them for that
  *     tenant's FlightSQL bearers. The manager-wide providers are never consulted, and neither is
  *     the FlightSQL handshake's chain: a tenant with no provider of its own answers 401.
  *   - The user name must be one that may name a row (`IdentityNaming`, the rule every plane
  *     applies): a blank name, or a name taken from an `email` claim the provider does not mark
  *     verified, is refused before any user lookup.
  *   - An `exp` claim is required. The authenticator refuses an expired token but accepts one with
  *     no expiry at all, which would be a bearer valid forever.
  *   - The user the token names must be provisioned in the path tenant and enabled. A tenant-less
  *     superuser row of the same name (which the tenant-scoped login lookup also returns) is never
  *     matched, so a tenant administrator who controls the IdP cannot mint a token for a superuser.
  *
  * The roles handed on are the token's own role names (`AuthenticatedProfile.tokenRoles`), never
  * the profile's `role`, which for a token with no role claim is a default that grants nothing and
  * must not stand for a tenant role of that name; the groups are the token's. Blank names are
  * dropped, as `EdgeHandshake` drops them. The principal is unrestricted: an OIDC token carries no
  * QoD scope, and the user's grants apply in full.
  *
  * A tenant that is disabled answers like an unknown one, before its provider is asked: the rule
  * `PatAuthenticator` applies to a PAT whose owner's tenant is disabled.
  *
  * Every refusal is [[RestError.Unauthorized]], which the edge answers with its one 401 and counts
  * against the client. Two answers are not refusals and are never counted, since they say nothing
  * about the token: [[RestError.AuthUnavailable]] when the provider could not judge it
  * (`BearerVerdict.Unavailable`: its key set unreachable, malformed or its refresh rate-limited),
  * and [[RestError.AuthBusy]] when `maxVerificationsPerTenant` of the tenant's tokens are already
  * being verified. Both are 503 with `Retry-After`. Only the provider's name and the tenant are
  * logged (at DEBUG): the provider's reason can quote claims.
  *
  * The verification gate. A verification normally takes well under a millisecond (the key set is
  * cached), but one waiting on a slow or hanging issuer holds a thread and the edge's in-flight
  * permit for as long as Nimbus waits on the key set (up to 15 s). A tenant admin picks the issuer,
  * so without a bound a dozen clients sending that tenant's path a junk JWT would hold all
  * `maxConcurrentRequests` permits and the edge would answer `503 edge_busy` to every tenant. So at
  * most `maxVerificationsPerTenant` verifications of one tenant run at once and the next fails fast
  * with `AuthBusy`: a hanging issuer costs that tenant its JWT logins, and every other tenant at
  * most that many permits per hanging issuer. The gate counts only registered, enabled tenants (it
  * is asked after both checks, so a path cannot add an entry), and an entry is removed when its
  * count falls to zero: it holds at most one entry per tenant with a verification in flight, which
  * the edge's own in-flight cap bounds too.
  *
  * `findUser` is the tenant-scoped login lookup (`PoolSupervisor.findUserForLogin`).
  */
final class RestOidc(
    tenantId: String => Option[String],
    providerFor: String => Option[BearerAuthProvider],
    findUser: (String, String) => Option[RbacUser],
    tenantDisabled: String => Boolean = _ => false,
    maxVerificationsPerTenant: Int = Int.MaxValue
) extends LazyLogging:

  /** Verifications in flight per tenant; an entry leaves at zero. */
  private val inFlight = new ConcurrentHashMap[String, Integer]()

  /** Takes one of the tenant's verification slots; false when they are all taken. */
  private def enter(tid: String): Boolean =
    var taken = false
    inFlight.compute(
      tid,
      (_, n) =>
        val held = if n == null then 0 else n.intValue
        if held >= maxVerificationsPerTenant then n
        else
          taken = true
          Integer.valueOf(held + 1)
    )
    taken

  private def leave(tid: String): Unit =
    inFlight.computeIfPresent(
      tid,
      (_, n) => if n.intValue <= 1 then null else Integer.valueOf(n.intValue - 1)
    ): Unit

  /** Tenants with a verification in flight (a spec's view of the gate's bound). */
  private[rest] def tenantsInFlight: Int = inFlight.size

  def resolve(pathTenant: String, token: String): Either[RestError, RestPrincipal] =
    val refused = Left(RestError.Unauthorized)
    tenantId(pathTenant).filter(_ == pathTenant).filterNot(tenantDisabled) match
      case None      => refused
      case Some(tid) =>
        providerFor(tid) match
          case None           => refused
          case Some(provider) =>
            if !enter(tid) then
              logger.debug(s"rest: bearer JWT verifications for tenant '$tid' are all taken")
              Left(RestError.AuthBusy)
            else
              val verdict =
                try provider.verify(token)
                finally leave(tid)
              verdict match
                case BearerVerdict.Unavailable(_) =>
                  logger.debug(s"rest: ${provider.name} could not judge a bearer JWT for '$tid'")
                  Left(RestError.AuthUnavailable)
                case BearerVerdict.Refused(_) =>
                  logger.debug(s"rest: ${provider.name} refused a bearer JWT for tenant '$tid'")
                  refused
                case BearerVerdict.Verified(profile) =>
                  bind(tid, profile).toRight(RestError.Unauthorized)

  private def bind(tid: String, profile: AuthenticatedProfile): Option[RestPrincipal] =
    for
      _ <- Option.when(IdentityNaming.userNameMayBindRow(profile))(()).orElse {
        logger.debug(s"rest: a bearer JWT for tenant '$tid' names no user a row may bind")
        None
      }
      _ <- Option.when(profile.claims.contains("exp"))(()).orElse {
        logger.debug(s"rest: a bearer JWT for tenant '$tid' carries no exp claim")
        None
      }
      user <- findUser(tid, profile.username).filter(u => u.tenant.contains(tid) && u.enabled)
    yield RestPrincipal(
      user = user,
      restriction = TokenRestriction.Unrestricted,
      patId = None,
      jwtRoles = profile.tokenRoles.filter(_.nonEmpty),
      jwtGroups = profile.groups.filter(_.nonEmpty),
      jwtClaims = profile.claims
    )

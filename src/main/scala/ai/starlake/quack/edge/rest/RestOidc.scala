package ai.starlake.quack.edge.rest

import ai.starlake.quack.edge.auth.{BearerAuthProvider, IdentityNaming}
import ai.starlake.quack.ondemand.auth.TokenRestriction
import ai.starlake.quack.ondemand.state.RbacUser
import com.typesafe.scalalogging.LazyLogging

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
  * Every refusal is `None`, which the edge answers with its one 401. Only the provider's name and
  * the tenant are logged (at DEBUG): the provider's reason can quote claims.
  *
  * `findUser` is the tenant-scoped login lookup (`PoolSupervisor.findUserForLogin`).
  */
final class RestOidc(
    tenantId: String => Option[String],
    providerFor: String => Option[BearerAuthProvider],
    findUser: (String, String) => Option[RbacUser]
) extends LazyLogging:

  def resolve(pathTenant: String, token: String): Option[RestPrincipal] =
    for
      tid      <- tenantId(pathTenant).filter(_ == pathTenant)
      provider <- providerFor(tid)
      profile  <- provider.authenticate(token) match
        case Right(p) => Some(p)
        case Left(_)  =>
          logger.debug(s"rest: ${provider.name} refused a bearer JWT for tenant '$tid'")
          None
      if IdentityNaming.userNameMayBindRow(profile) || {
        logger.debug(s"rest: a bearer JWT for tenant '$tid' names no user a row may bind")
        false
      }
      if profile.claims.contains("exp") || {
        logger.debug(s"rest: a bearer JWT for tenant '$tid' carries no exp claim")
        false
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

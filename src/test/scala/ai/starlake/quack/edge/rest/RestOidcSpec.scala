package ai.starlake.quack.edge.rest

import ai.starlake.quack.edge.auth.{BearerAuthProvider, OidcBearerAuthenticator}
import ai.starlake.quack.ondemand.auth.TokenRestriction
import ai.starlake.quack.ondemand.state.RbacUser
import ai.starlake.quack.security.{JwtTestSigner, MockOidcServer}
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.{JWSAlgorithm, JWSHeader}
import com.nimbusds.jwt.{JWTClaimsSet, SignedJWT}
import org.scalatest.BeforeAndAfterAll
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import java.time.{Duration, Instant}
import java.util.Date
import scala.collection.mutable.ListBuffer

/** Bearer JWTs on the REST data edge, verified by a real [[OidcBearerAuthenticator]] against a
  * WireMock IdP: only the path tenant's own provider is asked, and only for a registered tenant
  * named exactly; an `exp` claim is required; the user name must be one a row may bind
  * (`IdentityNaming`); the user must be provisioned, enabled and tenant-scoped in the path tenant;
  * the roles handed on are the token's own.
  */
class RestOidcSpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll:

  private lazy val idp = MockOidcServer.boot()

  override def afterAll(): Unit =
    acmeProvider.close()
    idp.shutdown()

  private val Audience = "rest-client"

  /** Every refusal: the one 401. */
  private val Refused = Left(RestError.Unauthorized)

  private lazy val acmeProvider =
    new OidcBearerAuthenticator("keycloak", s"${idp.baseUrl}/jwks", idp.issuer, Audience, "role")

  /** Which tenant's provider was asked for. */
  private val asked = ListBuffer.empty[String]

  /** Which user names were looked up. */
  private val looked = ListBuffer.empty[String]

  private val users = List(
    RbacUser("u-alice", Some("acme"), "alice", "user"),
    RbacUser("u-bob", Some("acme"), "bob", "user", enabled = false),
    RbacUser("u-mail", Some("acme"), "mallory@example.com", "user"),
    // A tenant-less superuser row: the tenant lookup returns it when no acme row of that name
    // exists, exactly as `findUserForLogin` does.
    RbacUser("u-root", None, "root", "admin"),
    RbacUser("u-gina", Some("globex"), "gina", "user")
  )

  private lazy val oidc = new RestOidc(
    tenantId = t => Set("acme", "globex").find(_ == t.toLowerCase),
    providerFor = t =>
      asked += t
      Option.when(t == "acme")(acmeProvider: BearerAuthProvider)
    ,
    findUser = (t, u) =>
      looked += u
      users
        .find(r => r.username == u && r.tenant.contains(t))
        .orElse(users.find(r => r.username == u && r.tenant.isEmpty))
  )

  private def claims(
      sub: String = "alice",
      exp: Option[Instant] = Some(Instant.now().plus(Duration.ofMinutes(5))),
      issuer: String = idp.issuer,
      audience: String = Audience,
      role: Option[String] = Some("analyst"),
      extra: Map[String, Any] = Map.empty
  ): JWTClaimsSet =
    val b = new JWTClaimsSet.Builder()
      .issuer(issuer)
      .audience(audience)
      .subject(sub)
      .issueTime(Date.from(Instant.now()))
      .claim("groups", java.util.List.of("finance", ""))
    role.foreach(r => b.claim("role", r))
    extra.foreach((k, v) => b.claim(k, v.asInstanceOf[AnyRef]))
    exp.foreach(e => b.expirationTime(Date.from(e)))
    b.build()

  "resolve" should "map a verified token of the tenant's provider to the provisioned user" in {
    val p = oidc.resolve("acme", JwtTestSigner.mintRaw(claims())).toOption.get
    p.user.id shouldBe "u-alice"
    p.patId shouldBe None
    p.restriction shouldBe TokenRestriction.Unrestricted
    p.jwtRoles shouldBe Set("analyst")
    p.jwtGroups should contain("finance")
    p.jwtGroups should not contain ""
    p.jwtClaims.keySet should contain allOf ("exp", "sub", "iss")
  }

  it should "hand on the token's own roles only, never the profile's default role" in {
    // No role claim: the profile's `role` is a default that must not stand for a tenant role.
    val p = oidc.resolve("acme", JwtTestSigner.mintRaw(claims(role = None))).toOption.get
    p.jwtRoles shouldBe empty
  }

  it should "refuse a token without an exp claim" in {
    oidc.resolve("acme", JwtTestSigner.mintRaw(claims(exp = None))) shouldBe Refused
  }

  it should "refuse an expired token, a foreign issuer and a foreign audience" in {
    val past = Some(Instant.now().minus(Duration.ofHours(1)))
    oidc.resolve("acme", JwtTestSigner.mintRaw(claims(exp = past))) shouldBe Refused
    oidc.resolve("acme", JwtTestSigner.mintRaw(claims(issuer = "https://evil"))) shouldBe Refused
    oidc.resolve("acme", JwtTestSigner.mintRaw(claims(audience = "other-app"))) shouldBe Refused
  }

  it should "refuse a token signed by another key, and an unsigned one" in {
    val rogue  = new RSAKeyGenerator(2048).keyID(JwtTestSigner.keyPair.getKeyID).generate()
    val forged = new SignedJWT(
      new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rogue.getKeyID).build(),
      claims()
    )
    forged.sign(new RSASSASigner(rogue.toRSAPrivateKey))
    oidc.resolve("acme", forged.serialize()) shouldBe Refused
    val none = JwtTestSigner.unsigned(claims())
    oidc.resolve("acme", none) shouldBe Refused
    // With a junk signature segment it still is not a signed token.
    oidc.resolve("acme", none + "c2ln") shouldBe Refused
  }

  it should "refuse a user that is unprovisioned, disabled or a tenant-less superuser" in {
    oidc.resolve("acme", JwtTestSigner.mintRaw(claims(sub = "nobody"))) shouldBe Refused
    oidc.resolve("acme", JwtTestSigner.mintRaw(claims(sub = "bob"))) shouldBe Refused
    oidc.resolve("acme", JwtTestSigner.mintRaw(claims(sub = "root"))) shouldBe Refused
    // A user of another tenant is not provisioned in this one.
    oidc.resolve("acme", JwtTestSigner.mintRaw(claims(sub = "gina"))) shouldBe Refused
  }

  it should "refuse a name taken from an unverified email claim before any user lookup" in {
    looked.clear()
    // No preferred_username: the authenticator names the user by the email claim.
    val unverified = claims(sub = "s-1", extra = Map("email" -> "mallory@example.com"))
    oidc.resolve("acme", JwtTestSigner.mintRaw(unverified)) shouldBe Refused
    val notTrue = claims(
      sub = "s-1",
      extra = Map("email" -> "mallory@example.com", "email_verified" -> "True")
    )
    oidc.resolve("acme", JwtTestSigner.mintRaw(notTrue)) shouldBe Refused
    looked shouldBe empty
    // Verified, the same address names the row.
    val verified = claims(
      sub = "s-1",
      extra = Map("email" -> "mallory@example.com", "email_verified" -> true)
    )
    oidc.resolve("acme", JwtTestSigner.mintRaw(verified)).map(_.user.id) shouldBe Right("u-mail")
    // A preferred_username is a name the IdP assigned: it counts as it is.
    val preferred = claims(
      sub = "s-1",
      extra = Map("preferred_username" -> "alice", "email" -> "mallory@example.com")
    )
    oidc.resolve("acme", JwtTestSigner.mintRaw(preferred)).map(_.user.id) shouldBe Right("u-alice")
  }

  it should "refuse a blank user name before any user lookup" in {
    looked.clear()
    val blank = claims(sub = "s-1", extra = Map("preferred_username" -> "  "))
    oidc.resolve("acme", JwtTestSigner.mintRaw(blank)) shouldBe Refused
    looked shouldBe empty
  }

  it should "ask only the path tenant's provider, and never one for an unknown tenant" in {
    asked.clear()
    val token = JwtTestSigner.mintRaw(claims(sub = "gina"))
    // globex is registered but has no provider of its own: no fallback to any other provider.
    oidc.resolve("globex", token) shouldBe Refused
    oidc.resolve("no_such_tenant", token) shouldBe Refused
    // The path must name the tenant exactly.
    oidc.resolve("ACME", JwtTestSigner.mintRaw(claims())) shouldBe Refused
    asked.toList shouldBe List("globex")
  }

  "RestAuth.authenticate" should "hand a JWT-shaped bearer to the path tenant's resolver" in {
    val token = JwtTestSigner.mintRaw(claims())
    val out   = RestAuth.authenticate(List(s"Bearer $token"), _ => None, "acme", oidc.resolve)
    out.map(_.user.id) shouldBe Right("u-alice")
    out.map(p => RestAuth.callerFor(p).superuserAdmissible) shouldBe Right(false)
    RestAuth.authenticate(List(s"Bearer $token"), _ => None, "globex", oidc.resolve) shouldBe
      Left(RestError.Unauthorized)
    // An unsigned token never reaches the resolver at all.
    val seen = ListBuffer.empty[String]
    RestAuth.authenticate(
      List(s"Bearer ${JwtTestSigner.unsigned(claims())}"),
      _ => None,
      "acme",
      (_, t) => { seen += t; Refused }
    ) shouldBe Left(RestError.Unauthorized)
    seen shouldBe empty
  }

  "an identity provider outage" should "answer 503 auth_unavailable, never the 401, and not count" in {
    // A key set nothing serves: the provider cannot judge any token, good or bad.
    val closedPort = {
      val s = new java.net.ServerSocket(0);
      try s.getLocalPort
      finally s.close()
    }
    val down = new OidcBearerAuthenticator(
      "keycloak",
      s"http://127.0.0.1:$closedPort/jwks",
      idp.issuer,
      Audience,
      "role"
    )
    try
      val oidcDown = new RestOidc(
        tenantId = t => Option.when(t == "acme")(t),
        providerFor = _ => Some(down),
        findUser = (_, u) => users.find(r => r.username == u && r.tenant.contains("acme"))
      )
      // The first ask reads the key set and fails; the next is the rate-limited refresh: both are
      // the outage.
      (1 to 3).foreach { _ =>
        val out = oidcDown.resolve("acme", JwtTestSigner.mintRaw(claims()))
        out shouldBe Left(RestError.AuthUnavailable)
        AuthThrottle.counts(out.left.toOption.get) shouldBe false
      }
      // Through the edge's intake too: the 503 is not folded into the 401.
      RestAuth.authenticate(
        List(s"Bearer ${JwtTestSigner.mintRaw(claims())}"),
        _ => None,
        "acme",
        oidcDown.resolve
      ) shouldBe Left(RestError.AuthUnavailable)
      oidcDown.tenantsInFlight shouldBe 0
    finally down.close()
  }

  "a disabled tenant" should "have its tokens refused before its provider is asked" in {
    asked.clear()
    val disabled = new RestOidc(
      tenantId = t => Option.when(t == "acme")(t),
      providerFor = t =>
        asked += t
        Some(acmeProvider)
      ,
      findUser = (_, u) => users.find(r => r.username == u && r.tenant.contains("acme")),
      tenantDisabled = _ == "acme"
    )
    disabled.resolve("acme", JwtTestSigner.mintRaw(claims())) shouldBe Refused
    asked shouldBe empty
    // The same token while the tenant is enabled.
    oidc.resolve("acme", JwtTestSigner.mintRaw(claims())).map(_.user.id) shouldBe Right("u-alice")
  }

  "the verification gate" should "fail fast past maxVerificationsPerTenant, per tenant, and empty out" in {
    import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
    val entered = new CountDownLatch(2)
    val release = new CountDownLatch(1)
    // A provider whose verification hangs, as one waiting on a hanging issuer's key set does.
    val hanging = new BearerAuthProvider:
      val name                           = "hanging"
      def authenticate(token: String)    = Left("unused")
      override def verify(token: String) =
        entered.countDown()
        release.await(10, TimeUnit.SECONDS)
        ai.starlake.quack.edge.auth.BearerVerdict.Refused("slow")
    val gated = new RestOidc(
      tenantId = t => Set("acme", "globex").find(_ == t),
      providerFor = t => Some(if t == "acme" then hanging else acmeProvider),
      findUser = (t, u) => users.find(r => r.username == u && r.tenant.contains(t)),
      maxVerificationsPerTenant = 2
    )
    val pool = Executors.newFixedThreadPool(2)
    try
      val held =
        (1 to 2).map(_ => pool.submit(() => gated.resolve("acme", JwtTestSigner.mintRaw(claims()))))
      entered.await(5, TimeUnit.SECONDS) shouldBe true
      // acme's two slots are held: the next one fails at once, without asking the provider.
      gated.resolve("acme", JwtTestSigner.mintRaw(claims())) shouldBe Left(RestError.AuthBusy)
      AuthThrottle.counts(RestError.AuthBusy) shouldBe false
      // Another tenant is not held back by acme's issuer.
      gated.resolve("globex", JwtTestSigner.mintRaw(claims(sub = "gina"))).map(_.user.id) shouldBe
        Right("u-gina")
      // An unregistered tenant never takes an entry.
      gated.resolve("nope", JwtTestSigner.mintRaw(claims())) shouldBe Refused
      gated.tenantsInFlight shouldBe 1
      release.countDown()
      held.foreach(_.get(5, TimeUnit.SECONDS) shouldBe Refused)
      gated.tenantsInFlight shouldBe 0
      // Free again.
      gated.resolve("acme", JwtTestSigner.mintRaw(claims())) shouldBe Refused
    finally pool.shutdownNow()
  }

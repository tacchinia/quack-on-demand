package ai.starlake.quack.edge.rest

import ai.starlake.quack.ondemand.auth.{PatPrincipal, SessionScope, TokenRestriction}
import ai.starlake.quack.ondemand.state.RbacUser
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

/** Bearer intake, tenant binding and the tools axis of the REST data edge, without the handler
  * around them. The OIDC resolver itself is [[RestOidcSpec]]'s.
  */
class RestAuthSpec extends AnyFlatSpec with Matchers:

  private val Token      = "qod_pat_alice"
  private val SuperToken = "qod_pat_root"

  private def pat(
      tenant: Option[String],
      restriction: TokenRestriction = TokenRestriction.Unrestricted
  ) =
    PatPrincipal(
      user = RbacUser("u1", tenant, "alice", if tenant.isEmpty then "admin" else "user"),
      patId = "pat-1",
      scope = SessionScope(superuser = tenant.isEmpty, manageableTenants = Set.empty),
      isAdmin = tenant.isEmpty,
      restriction = restriction
    )

  private val lookups = scala.collection.mutable.ListBuffer.empty[String]

  private val resolve: String => Option[PatPrincipal] = t =>
    lookups += t
    if t == Token then Some(pat(Some("acme")))
    else if t == SuperToken then Some(pat(None))
    else if t.startsWith("qod_pat_long") then Some(pat(Some("acme")))
    else None

  private def principal(
      tenant: Option[String],
      restriction: TokenRestriction = TokenRestriction.Unrestricted
  ) = RestPrincipal.of(pat(tenant, restriction))

  /** A JWT resolver that records what it was handed and admits every token as `dave` of acme. */
  private val jwts = scala.collection.mutable.ListBuffer.empty[(String, String)]

  private val Dave = RestPrincipal(
    RbacUser("u-dave", Some("acme"), "dave", "user"),
    TokenRestriction.Unrestricted,
    patId = None
  )

  private val recordingOidc: RestAuth.OidcResolver = (t, j) =>
    jwts += ((t, j))
    Right(Dave)

  private def authJwt(headers: String*) =
    RestAuth.authenticate(headers.toList, resolve, "acme", recordingOidc)

  private def auth(headers: String*) = RestAuth.authenticate(headers.toList, resolve)

  "authenticate" should "admit a live PAT bearer, whatever the scheme's case" in {
    auth(s"Bearer $Token").map(_.patId) shouldBe Right(Some("pat-1"))
    auth(s"bearer $Token").isRight shouldBe true
    auth(s"BEARER $Token").isRight shouldBe true
  }

  it should "answer one 401 for every other credential shape" in {
    val refused = List(
      Nil,
      List(s"Bearer $Token", s"Bearer $Token"),
      List("Basic YWxpY2U6c2VjcmV0"),
      List("Bearer "),
      List(Token),
      List("Bearer eyJhbGciOiJIUzI1NiJ9.e30.x"),
      List("Bearer qod_pat_unknown"),
      List(s"Bearer $SuperToken")
    )
    refused.foreach(h => RestAuth.authenticate(h, resolve) shouldBe Left(RestError.Unauthorized))
  }

  it should "refuse a superuser PAT with a body byte-identical to a garbage token's" in {
    auth(s"Bearer $SuperToken").left.map(_.toResponse) shouldBe
      auth("Bearer garbage").left.map(_.toResponse)
  }

  it should "never look up a token that is not a PAT" in {
    lookups.clear()
    auth("Bearer eyJhbGciOiJIUzI1NiJ9.e30.x")
    auth("Basic qod_pat_alice")
    lookups shouldBe empty
  }

  it should "accept a token of 8 KiB and refuse one byte more before any lookup" in {
    val at = "qod_pat_long" + "x" * (RestAuth.MaxTokenBytes - "qod_pat_long".length)
    at.length shouldBe RestAuth.MaxTokenBytes
    auth(s"Bearer $at").isRight shouldBe true
    lookups.clear()
    auth(s"Bearer ${at}x") shouldBe Left(RestError.Unauthorized)
    lookups shouldBe empty
  }

  "admit" should "bind the path tenant to the token's own tenant" in {
    val p = principal(Some("acme"))
    RestAuth.admit(p, "acme") shouldBe Right(())
    val other   = RestAuth.admit(p, "globex")
    val unknown = RestAuth.admit(p, "no_such_tenant")
    other shouldBe unknown
    other.left.map(_.toResponse._1.code) shouldBe Left(403)
    other.left.map(_.message) shouldBe Left("your token is scoped to tenant 'acme'")
  }

  it should "admit an unrestricted tools axis and one listing rest, and refuse any other list" in {
    def withTools(t: Option[Set[String]]) =
      principal(Some("acme"), TokenRestriction.Unrestricted.copy(tools = t))
    RestAuth.admit(withTools(None), "acme") shouldBe Right(())
    RestAuth.admit(withTools(Some(Set("rest", "run_sql"))), "acme") shouldBe Right(())
    RestAuth.admit(withTools(Some(Set("run_sql"))), "acme").left.map(_.code) shouldBe
      Left("forbidden")
    RestAuth.admit(withTools(Some(Set.empty)), "acme").left.map(_.code) shouldBe Left("forbidden")
  }

  "callerFor" should "build the caller McpDataTools builds for a PAT, tagged rest-data" in {
    val r = TokenRestriction.Unrestricted.copy(maxRows = Some(10), branchOnly = true)
    val c = RestAuth.callerFor(principal(Some("acme"), r))
    c.connectionId shouldBe "rest-pat-1"
    c.identity shouldBe "alice"
    c.patId shouldBe Some("pat-1")
    c.source shouldBe "rest-data"
    c.edge shouldBe "rest-data"
    c.system shouldBe false
    c.restriction shouldBe r
    c.preferredNode shouldBe None
    (c.jwtRoles, c.jwtGroups, c.jwtClaims) shouldBe (Set.empty, Set.empty, Map.empty)
    c.superuserAdmissible shouldBe false
  }

  it should "carry a JWT principal's roles, groups and claims, keyed per user, tagged rest-data" in {
    val p = Dave.copy(
      jwtRoles = Set("analyst"),
      jwtGroups = Set("finance", "analyst"),
      jwtClaims = Map("sub" -> "dave", "exp" -> "x")
    )
    val c = RestAuth.callerFor(p)
    c.connectionId shouldBe "rest-oidc-u-dave"
    c.identity shouldBe "dave"
    c.patId shouldBe None
    (c.source, c.edge) shouldBe ("rest-data", "rest-data")
    c.restriction shouldBe TokenRestriction.Unrestricted
    c.jwtRoles shouldBe Set("analyst")
    c.jwtGroups shouldBe Set("finance", "analyst")
    c.jwtClaims shouldBe Map("sub" -> "dave", "exp" -> "x")
    c.superuserAdmissible shouldBe false
    c.system shouldBe false
    // ... and the handshake request it connects with carries them.
    val req = c.authzRequest(ai.starlake.quack.model.PoolKey("acme", "sales", "p1"))
    (req.jwtRoles, req.jwtGroups, req.jwtClaims) shouldBe (c.jwtRoles, c.jwtGroups, c.jwtClaims)
    (req.superuserAdmissible, req.edge) shouldBe (false, "rest-data")
  }

  "authenticate with a JWT resolver" should "hand a compact JWS to the path tenant's resolver" in {
    jwts.clear()
    authJwt("Bearer a.b.c").map(_.user.id) shouldBe Right("u-dave")
    jwts.toList shouldBe List(("acme", "a.b.c"))
  }

  it should "never hand a PAT to the JWT resolver, nor a JWT to the PAT store" in {
    jwts.clear()
    lookups.clear()
    authJwt(s"Bearer $Token").map(_.patId) shouldBe Right(Some("pat-1"))
    // Even a PAT-prefixed bearer shaped like a JWS is a PAT, never a JWT.
    authJwt("Bearer qod_pat_x.y.z") shouldBe Left(RestError.Unauthorized)
    authJwt("Bearer a.b.c").isRight shouldBe true
    lookups.toList shouldBe List(Token, "qod_pat_x.y.z")
    jwts.toList shouldBe List(("acme", "a.b.c"))
  }

  it should "never hand an unsigned token, a JWE or another shape to the resolver" in {
    jwts.clear()
    val refused = List(
      "Bearer eyJhbGciOiJub25lIn0.e30.", // alg=none: an empty signature segment
      "Bearer a.b",
      "Bearer a.b.c.d.e",
      "Bearer a..c",
      "Bearer a.b.c=",
      "Bearer a.b.c d",
      "Basic a.b.c"
    )
    refused.foreach(h => withClue(h)(authJwt(h) shouldBe Left(RestError.Unauthorized)))
    jwts shouldBe empty
  }

  it should "refuse an overlong JWT before the resolver" in {
    jwts.clear()
    val body = "x" * (RestAuth.MaxTokenBytes - 4)
    authJwt(s"Bearer a.b.$body").isRight shouldBe true
    jwts.clear()
    authJwt(s"Bearer a.b.${body}x") shouldBe Left(RestError.Unauthorized)
    jwts shouldBe empty
  }

  it should "refuse a resolved principal that is not tenant-scoped" in {
    val root =
      RestPrincipal(RbacUser("u-root", None, "root", "admin"), TokenRestriction.Unrestricted, None)
    RestAuth.authenticate(List("Bearer a.b.c"), resolve, "acme", (_, _) => Right(root)) shouldBe
      Left(RestError.Unauthorized)
  }

  it should "pass the resolver's 503s through, never folded into the 401" in {
    for e <- List(RestError.AuthUnavailable, RestError.AuthBusy) do
      RestAuth.authenticate(List("Bearer a.b.c"), resolve, "acme", (_, _) => Left(e)) shouldBe
        Left(e)
      e.status.code shouldBe 503
      e.code shouldBe "auth_unavailable"
      // Neither says anything about the token: the throttle does not count them.
      AuthThrottle.counts(e) shouldBe false
  }

  it should "answer 401 to a JWT when no resolver is wired (PATs only)" in {
    RestAuth.authenticate(List("Bearer a.b.c"), resolve, "acme") shouldBe
      Left(RestError.Unauthorized)
  }

  "presentsCredential" should "hold only for one bearer that is a PAT or shaped like a JWS" in {
    RestAuth.presentsCredential(List("Bearer qod_pat_anything")) shouldBe true
    RestAuth.presentsCredential(List("Bearer aaa.bbb.ccc")) shouldBe true
    RestAuth.presentsCredential(Nil) shouldBe false
    RestAuth.presentsCredential(List("Basic dXNlcjpwYXNz")) shouldBe false
    RestAuth.presentsCredential(List("Bearer not-a-token")) shouldBe false
    RestAuth.presentsCredential(List("Bearer aaa.bbb.")) shouldBe false
    RestAuth.presentsCredential(List("Bearer qod_pat_a", "Bearer qod_pat_b")) shouldBe false
    RestAuth.presentsCredential(
      List("Bearer qod_pat_" + "x" * RestAuth.MaxTokenBytes)
    ) shouldBe false
  }

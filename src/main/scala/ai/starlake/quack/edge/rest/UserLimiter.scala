package ai.starlake.quack.edge.rest

import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger}
import scala.collection.mutable

/** A per-principal cap of the REST data edge: an HTTP-layer resource control bounding what one
  * authenticated principal can hold at once, outside the policy pipeline. The edge has two:
  *   - the in-flight cap ([[UserLimiter.apply]]): one slot per request, `maxConcurrentPerUser` per
  *     principal and `maxConcurrentRequests` for the edge. The edge's time cap is a bounded wait,
  *     not a cancellation, so without it one valid token could keep any number of statements
  *     running on the nodes at once;
  *   - the Parquet bodies: one per principal, `QOD_DATA_EDGE_MAX_CONCURRENT_PARQUET` for the whole
  *     edge, since each runs an in-process DuckDB of its own.
  *
  * A slot is keyed by `(tenant, userId)` of the request's principal (a PAT's OWNER, never the PAT;
  * a JWT's user), so minting more tokens buys no extra slots. At most `perUser` slots per user and
  * `total` for the whole edge; [[acquire]] says which one refused.
  *
  * A slot may be shared by several holders (a request and the node work it started). The slot is
  * reference-counted: the request holds it, every node call it starts [[UserLimiter.Hold.retain]]s
  * it, and it returns to the pool only when the LAST holder lets go. That is what keeps a slot
  * taken after the HTTP request gave up on a statement (504), and while a streamed body is still
  * being read from the node: the node call's hold is released only when its result is closed or the
  * call itself completes or fails. Every hold releases at most once, so a double release can never
  * raise the cap. State is per replica: under HA the effective budget is N times the configured
  * one.
  */
final class UserLimiter(val perUser: Int, val total: Int):

  private val perKey = mutable.HashMap.empty[(String, String), Int]
  private var all    = 0

  /** A slot for `user` (`(tenant, userId)`), or which cap refused it: the user's own first, as a
    * user at their cap is refused whatever the edge holds.
    */
  def acquire(user: (String, String)): Either[UserLimiter.Refusal, UserLimiter.Hold] =
    synchronized {
      val mine = perKey.getOrElse(user, 0)
      if mine >= perUser then Left(UserLimiter.Refusal.PerUser)
      else if all >= total then Left(UserLimiter.Refusal.Total)
      else
        perKey.update(user, mine + 1)
        all += 1
        Right(new Slot(user).firstHold)
    }

  /** A slot for `user` (`(tenant, userId)`), or None when a cap is reached. */
  def tryAcquire(user: (String, String)): Option[UserLimiter.Hold] = acquire(user).toOption

  /** Slots `user` holds right now. */
  def inFlight(user: (String, String)): Int = synchronized(perKey.getOrElse(user, 0))

  /** Slots held across the edge right now. */
  def inFlightTotal: Int = synchronized(all)

  private def free(user: (String, String)): Unit = synchronized {
    perKey
      .get(user)
      .foreach(n => if n <= 1 then perKey.remove(user) else perKey.update(user, n - 1))
    all -= 1
  }

  /** One acquired slot and the count of holders still using it. */
  private final class Slot(user: (String, String)):
    private val holders = new AtomicInteger(1)

    val firstHold: UserLimiter.Hold = new SlotHold

    private final class SlotHold extends UserLimiter.Hold:
      private val released = new AtomicBoolean(false)

      def retain(): UserLimiter.Hold =
        // Only while someone still holds the slot: a slot already freed is never revived.
        val live = holders.getAndUpdate(n => if n > 0 then n + 1 else n) > 0
        if live then new SlotHold else UserLimiter.Hold.Released

      def release(): Unit =
        if released.compareAndSet(false, true) && holders.decrementAndGet() == 0 then free(user)

object UserLimiter:

  /** The in-flight cap the `quack-data-edge` block configures: `maxConcurrentPerUser` per
    * principal, and as many slots for the edge as it answers requests at once
    * (`maxConcurrentRequests`). A slot outlives its request's permit (a statement still running
    * after a 504, a streamed body), so the edge-wide total binds on its own.
    */
  def apply(cfg: ai.starlake.quack.RestEdgeConfig): UserLimiter =
    new UserLimiter(perUser = cfg.maxConcurrentPerUser, total = cfg.maxConcurrentRequests)

  /** Which cap refused a slot. */
  enum Refusal:
    /** The principal holds `perUser` slots already. */
    case PerUser

    /** The edge holds `total` slots already. */
    case Total

  /** A share of one slot. [[release]] is idempotent; [[retain]] hands out another share that the
    * slot waits for too.
    */
  trait Hold:
    def retain(): Hold
    def release(): Unit

  object Hold:
    /** A share of a slot that is already free: holds nothing, frees nothing. */
    val Released: Hold = new Hold:
      def retain(): Hold  = this
      def release(): Unit = ()

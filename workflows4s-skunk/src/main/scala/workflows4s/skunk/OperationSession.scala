package workflows4s.skunk

import cats.effect.{IO, IOLocal, Ref}
import cats.effect.kernel.Resource
import skunk.{Session, Transaction}

/** Hands out the session of the currently running operation.
  *
  * A runtime operation (a wakeup, a signal, a query) leases exactly one session and passes it on to everything that runs inside it — replay, event
  * persistence, and database-backed engine hooks such as registry or wakeup updates. Participants that share the connection source therefore reuse
  * the session the operation already holds instead of leasing another one, which would deadlock a pool of size one.
  *
  * The session is carried in a fiber-local, not in a mutable field, so concurrent operations on the same instance (or on different instances) never
  * observe each other's session.
  */
object OperationSession {

  /** Creates the fiber-local that carries the session of the current operation. One per connection source, shared by all participants of that source.
    */
  def apply(): IO[OperationSession] = IOLocal(Option.empty[Lease]).map(new OperationSession(_))

}

class OperationSession private (local: IOLocal[Option[Lease]]) {

  /** Runs `f` on the session leased for the current operation and on the transaction that lease owns.
    *
    * If the operation already leased one — because it is nested inside another operation of the same fiber, or because another participant of the
    * same connection source started it — that session and transaction are reused. A nested operation therefore never acquires a second transaction:
    * Skunk rejects that, and the nested work is rolled back together with the outer operation anyway.
    *
    * Otherwise a session is leased from `sessions`, a transaction is opened on it, and both are released when the operation completes, fails, or is
    * cancelled. A call that arrives after the owning operation released its lease — for example from a timer fiber that inherited the fiber-local
    * value — does not reuse the released session, but leases a fresh one.
    */
  def use[T](sessions: Resource[IO, Session[IO]])(f: (Session[IO], Transaction[IO]) => IO[T]): IO[T] =
    local.get.flatMap {
      case Some(lease) => lease.isValid.flatMap(if _ then f(lease.session, lease.transaction) else leaseNew(sessions)(f))
      case None        => leaseNew(sessions)(f)
    }

  private def leaseNew[T](sessions: Resource[IO, Session[IO]])(f: (Session[IO], Transaction[IO]) => IO[T]): IO[T] =
    sessions.use { session =>
      Ref.of[IO, Boolean](true).flatMap { valid =>
        session.transaction.use { transaction =>
          // Publish the lease before running `f`, and withdraw it before the transaction and the session are released: the
          // guarantee below runs first, so a fiber that inherited the local value can no longer reuse this lease.
          local.set(Some(new Lease(session, transaction, valid))) *> f(session, transaction).guarantee(local.set(None) *> valid.set(false))
        }
      }
    }

}

/** A leased session together with the transaction that lease owns.
  *
  * `valid` says whether the lease is still held. It is needed because Cats Effect copies fiber-local values into child fibers: clearing the parent's
  * value does not clear a copy that a child fiber already inherited. Without it, a fiber started inside an operation would keep handing out that
  * operation's session after the operation returned it to the pool. Every lease owns a fresh flag, so a session that the pool hands to somebody else
  * later cannot be mistaken for a live lease.
  */
final private[skunk] class Lease private[skunk] (val session: Session[IO], val transaction: Transaction[IO], valid: Ref[IO, Boolean]) {
  private[skunk] def isValid: IO[Boolean] = valid.get
}

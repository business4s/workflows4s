package workflows4s.skunk

import cats.effect.syntax.all.*
import cats.syntax.all.*
import cats.effect.kernel.{Concurrent, Ref, Resource}
import cats.effect.IO
import skunk.{Session, Transaction}

/** Hands out the session of the currently running operation.
  *
  * A runtime operation (a wakeup, a signal, a query) leases exactly one session and passes it on to everything that runs inside it — replay, event
  * persistence, and database-backed engine hooks such as registry or wakeup updates. Participants that share the connection source therefore reuse
  * the session the operation already holds instead of leasing another one, which would deadlock a pool of size one.
  *
  * Implementations carry that session per fiber, not in a mutable field, so concurrent operations on the same instance (or on different instances)
  * never observe each other's session. This module ships one for `IO` ([[OperationSession.apply]]) and one for any effect that can supply a per-fiber
  * [[FiberLocal]] slot ([[OperationSession.fiberLocal]]).
  */
trait OperationSession[F[_]] {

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
  def use[T](sessions: Resource[F, Session[F]])(f: (Session[F], Transaction[F]) => F[T]): F[T]

}

object OperationSession {

  /** Creates the `IO` implementation, carrying the session in an [[cats.effect.IOLocal]]. One per connection source, shared by all participants of
    * that source.
    */
  def apply(): IO[OperationSession[IO]] = FiberLocal.forIO(Option.empty[Lease[IO]]).map(new FiberLocalOperationSession(_))

  /** Creates an implementation on top of a per-fiber [[FiberLocal]] slot, for effects beyond `IO`.
    *
    * The slot has to keep fibers apart: a fiber must never read the lease another fiber published. Anything coarser — a field on the runtime, a plain
    * shared ref — lets concurrent operations work on each other's session.
    *
    * Whether a fiber forked from another one inherits the value as of the fork is up to the slot. A slot that inherits — `IOLocal`, and a ZIO
    * `FiberRef` — lets work that a forked fiber runs inside an operation join that operation's transaction; one that does not lets the fork lease a
    * session of its own, which costs an extra connection and, on a small pool, waits for the connection the operation holds.
    */
  def fiberLocal[F[_]](local: FiberLocal[F, Option[Lease[F]]])(using F: Concurrent[F], refs: Ref.Make[F]): OperationSession[F] =
    new FiberLocalOperationSession(local)

}

/** Leases one session per operation and publishes it through a per-fiber slot, so nested participants find it. */
private class FiberLocalOperationSession[F[_]: Concurrent: Ref.Make](local: FiberLocal[F, Option[Lease[F]]]) extends OperationSession[F] {

  override def use[T](sessions: Resource[F, Session[F]])(f: (Session[F], Transaction[F]) => F[T]): F[T] =
    local.get.flatMap {
      case Some(lease) => lease.isValid.flatMap(if _ then f(lease.session, lease.transaction) else leaseNew(sessions)(f))
      case None        => leaseNew(sessions)(f)
    }

  private def leaseNew[T](sessions: Resource[F, Session[F]])(f: (Session[F], Transaction[F]) => F[T]): F[T] =
    sessions.use { session =>
      Ref.of[F, Boolean](true).flatMap { valid =>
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
  * `valid` says whether the lease is still held. It is needed because fiber-local values are copied into child fibers: clearing the parent's value
  * does not clear a copy that a child fiber already inherited. Without it, a fiber started inside an operation would keep handing out that
  * operation's session after the operation returned it to the pool. Every lease owns a fresh flag, so a session that the pool hands to somebody else
  * later cannot be mistaken for a live lease.
  */
final class Lease[F[_]] private[skunk] (val session: Session[F], val transaction: Transaction[F], valid: Ref[F, Boolean]) {
  private[skunk] def isValid: F[Boolean] = valid.get
}

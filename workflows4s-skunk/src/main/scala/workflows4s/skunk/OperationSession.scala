package workflows4s.skunk

import cats.effect.{IO, IOLocal}
import cats.effect.kernel.Resource
import skunk.Session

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
  def apply(): IO[OperationSession] = IOLocal(Option.empty[Session[IO]]).map(new OperationSession(_))

}

class OperationSession private (local: IOLocal[Option[Session[IO]]]) {

  /** Runs `f` on the session leased for the current operation. If the operation already leased one — because it is nested inside another operation of
    * the same fiber, or because another participant of the same connection source started it — that session is reused. Otherwise a session is leased
    * from `sessions` and released when the operation completes, fails, or is cancelled.
    */
  def use[T](sessions: Resource[IO, Session[IO]])(f: Session[IO] => IO[T]): IO[T] =
    local.get.flatMap {
      case Some(session) => f(session)
      case None          =>
        sessions.use { session =>
          local.set(Some(session)) *> f(session).guarantee(local.set(None))
        }
    }

}

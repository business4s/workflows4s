package workflows4s.skunk

import cats.effect.{IO, IOLocal}

/** Per-fiber storage: a fiber reads the value that was stored on its own fiber, never the one another fiber stored.
  *
  * [[OperationSession]] uses such a slot to publish the session that the currently running operation leased, so that everything nested inside that
  * operation — replay, event persistence, and database-backed engine hooks — finds it without the caller threading the session through.
  *
  * Cats Effect ships fiber-locals for `IO` only ([[cats.effect.IOLocal]], see [[FiberLocal.forIO]]). An effect beyond `IO` provides the slot from a
  * primitive of its own and hands it to [[OperationSession.fiberLocal]].
  */
trait FiberLocal[F[_], A] {

  def get: F[A]
  def set(a: A): F[Unit]

}

object FiberLocal {

  /** A slot for `IO`, backed by an [[cats.effect.IOLocal]]. Allocated in `IO` because that is what the primitive requires. */
  def forIO[A](initial: A): IO[FiberLocal[IO, A]] =
    IOLocal(initial).map { local =>
      new FiberLocal[IO, A] {
        override def get: IO[A]          = local.get
        override def set(a: A): IO[Unit] = local.set(a)
      }
    }

}

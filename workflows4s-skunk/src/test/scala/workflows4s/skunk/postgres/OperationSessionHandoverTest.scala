package workflows4s.skunk.postgres

import cats.effect.IO
import cats.effect.kernel.Ref
import cats.effect.unsafe.implicits.global
import org.scalatest.freespec.AnyFreeSpec
import skunk.{Query, Session, Void}
import skunk.codec.all.int4
import skunk.implicits.*
import workflows4s.skunk.postgres.testing.PostgresSuite
import workflows4s.skunk.postgres.testing.ZioTaskSupport
import workflows4s.skunk.postgres.testing.ZioTaskSupport.{taskConsole, taskNetwork}
import zio.interop.catz.*
import zio.{Task, Unsafe}

import scala.concurrent.duration.*

/** The handover of a runtime operation — lock, replay, event persistence and engine hooks in one transaction — depends on nested work finding the
  * lease of the operation that is running. That has to hold for work the operation forks, not only for work on its own fiber: a slot that does not
  * inherit into forked fibers would let a forked call lease a second session, which on a pool of one waits for the connection the operation holds
  * until it is done.
  *
  * Both slots this module can produce inherit — cats-effect's `IOLocal` and ZIO's `FiberRef` — and this suite checks that they do.
  */
class OperationSessionHandoverTest extends AnyFreeSpec with PostgresSuite {

  /** Outer call's connection and the one the call forked inside the operation ended up with. */
  private type Observed = (Int, Option[Int])

  private val backendPid: Query[Void, Int] = sql"select pg_backend_pid()".query(int4)

  /** The connection a session runs on, which makes "was that the same session?" answerable. */
  private def pidOf[F[_]](session: Session[F]): F[Int] = session.unique(backendPid)

  private def joined(outer: Int, observed: Observed): Boolean = observed._2.contains(outer)

  "IO" - {
    "should let a call on a fiber forked inside the operation reuse its session" in {
      val program: IO[Observed] = pooledSessionResource(1).use { sessions =>
        val op = operationSession
        op.use(sessions) { (session, _) =>
          for {
            outer <- pidOf(session)
            seen  <- Ref.of[IO, Option[Int]](None)
            // Forked while the operation holds its session; reports the connection it ended up with.
            _     <- op.use(sessions)((s, _) => pidOf(s)).flatMap(pid => seen.set(Some(pid))).start.flatMap(_.join)
            inner <- seen.get
          } yield (outer, inner)
        }
      }

      // Raises on timeout, so a handover that does not join shows up as a failed test rather than a hung suite.
      val observed = program.timeout(30.seconds).unsafeRunSync()
      assert(joined(outer = observed._1, observed), s"expected the forked call to reuse the session, got $observed")
    }
  }

  "ZIO Task" - {
    "should let a call on a fiber forked inside the operation reuse its session" in {
      given org.typelevel.otel4s.trace.TracerProvider[Task]  = org.typelevel.otel4s.trace.TracerProvider.noop[Task]
      given org.typelevel.otel4s.metrics.MeterProvider[Task] = org.typelevel.otel4s.metrics.MeterProvider.noop[Task]

      val program: Task[Observed] = builderFor[Task].pooled(1).use { sessions =>
        val op = ZioTaskSupport.operationSession
        op.use(sessions) { (session, _) =>
          for {
            outer <- pidOf(session)
            seen  <- zio.Ref.make(Option.empty[Int])
            _     <- op.use(sessions)((s, _) => pidOf(s)).flatMap(pid => seen.set(Some(pid))).fork.flatMap(_.join.unit)
            inner <- seen.get
          } yield (outer, inner)
        }
      }

      val observed = Unsafe.unsafe { implicit unsafe =>
        zio.Runtime.default.unsafe.run(program.timeout(zio.Duration.fromScala(30.seconds))).getOrThrow()
      }
      assert(observed.exists(o => joined(o._1, o)), s"expected the forked call to reuse the session, got $observed")
    }
  }

}

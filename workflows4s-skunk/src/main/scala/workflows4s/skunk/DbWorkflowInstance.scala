package workflows4s.skunk

import cats.Monad
import cats.effect.IO
import cats.effect.IOLocal
import cats.effect.kernel.Resource
import com.typesafe.scalalogging.StrictLogging
import skunk.Session
import workflows4s.runtime.instanceengine.WorkflowInstanceEngine
import workflows4s.runtime.{WorkflowInstanceBase, WorkflowInstanceId}
import workflows4s.wio.*

/** Workflow instance that holds no database connection of its own. Every operation leases a session from `sessions` for the duration of that
  * operation and gives it back afterwards, so a pooled session resource is never exhausted by the number of created handles.
  *
  * Within one operation the leased session is passed on via a fiber-local (`IOLocal`), not a mutable field, so concurrent operations on the same
  * handle cannot observe each other's session. That keeps lock, replay and all writes of an operation in a single transaction: an event written by
  * `persistEvent` is rolled back together with the operation if a later step (e.g. a registry update) fails.
  */
class DbWorkflowInstance[Ctx <: WorkflowContext](
    val id: WorkflowInstanceId,
    baseWorkflow: ActiveWorkflow[Ctx],
    storage: WorkflowStorage[WCEvent[Ctx]],
    fEngine: WorkflowInstanceEngine[IO, Ctx],
    sessions: Resource[IO, Session[IO]],
) extends WorkflowInstanceBase[IO, Ctx]
    with StrictLogging {

  override protected given fMonad: Monad[IO] = Monad[IO]

  override protected val engine: WorkflowInstanceEngine[IO, Ctx] = fEngine

  private val currentSession: IO[IOLocal[Option[Session[IO]]]] = IOLocal(Option.empty[Session[IO]])

  /** Runs `f` on a session leased from the pool; the session is released when the operation completes, fails, or is cancelled. Nested calls reuse the
    * session already leased by the enclosing operation instead of checking out another one.
    */
  private def withSession[T](f: Session[IO] => IO[T]): IO[T] =
    currentSession.flatMap { local =>
      local.get.flatMap {
        case Some(session) => f(session)
        case None          =>
          sessions.use { session =>
            local.set(Some(session)) *> f(session).guarantee(local.set(None))
          }
      }
    }

  override protected def getWorkflow: IO[ActiveWorkflow[Ctx]] =
    withSession { session =>
      storage
        .getEvents(session, id)
        .fold(baseWorkflow)((state, event) => engine.processEvent(state, event).unsafeRun())
        .compile
        .lastOrError
    }

  override protected def persistEvent(event: WCEvent[Ctx]): IO[Unit] =
    withSession(session => storage.saveEvent(session, id, event))

  override protected def updateState(newState: ActiveWorkflow[Ctx]): IO[Unit] = Monad[IO].unit

  override protected def lockState[T](update: ActiveWorkflow[Ctx] => IO[T]): IO[T] =
    // Lock, replay and all writes of one operation run in a single transaction on one leased session.
    // The transaction-level advisory lock is released together with that transaction, i.e. before the session goes back to the pool.
    withSession { session =>
      session.transaction.use { _ =>
        storage.lockWorkflow(session, id) *> getWorkflow.flatMap(update)
      }
    }
}

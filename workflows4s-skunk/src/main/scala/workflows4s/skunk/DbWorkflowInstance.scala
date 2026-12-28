package workflows4s.skunk

import cats.Monad
import cats.effect.IO
import cats.effect.kernel.Resource
import com.typesafe.scalalogging.StrictLogging
import skunk.Session
import workflows4s.runtime.instanceengine.WorkflowInstanceEngine
import workflows4s.runtime.{WorkflowInstanceBase, WorkflowInstanceId}
import workflows4s.wio.*

/** Workflow instance that holds no database connection of its own. Every operation leases a session from `sessions` for the duration of that
  * operation and gives it back afterwards, so a pooled session resource is never exhausted by the number of created handles.
  *
  * The session is scoped to the operation via [[OperationSession]], not kept in a mutable field, so concurrent operations on the same handle cannot
  * observe each other's session. Everything that runs inside an operation — lock, replay, event persistence, and database-backed engine hooks such as
  * registry or wakeup updates — reuses that one session. That keeps an operation in a single transaction: an event written by `persistEvent` is
  * rolled back together with the operation if a later step fails.
  */
class DbWorkflowInstance[Ctx <: WorkflowContext](
    val id: WorkflowInstanceId,
    baseWorkflow: ActiveWorkflow[Ctx],
    storage: WorkflowStorage[WCEvent[Ctx]],
    fEngine: WorkflowInstanceEngine[IO, Ctx],
    sessions: Resource[IO, Session[IO]],
    operationSession: OperationSession,
) extends WorkflowInstanceBase[IO, Ctx]
    with StrictLogging {

  override protected given fMonad: Monad[IO] = Monad[IO]

  override protected val engine: WorkflowInstanceEngine[IO, Ctx] = fEngine

  private def withSession[T](f: Session[IO] => IO[T]): IO[T] =
    operationSession.use(sessions)(f)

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

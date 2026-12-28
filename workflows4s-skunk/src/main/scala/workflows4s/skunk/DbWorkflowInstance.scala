package workflows4s.skunk

import cats.Monad
import cats.effect.IO
import cats.effect.std.Semaphore
import com.typesafe.scalalogging.StrictLogging
import skunk.Session
import workflows4s.runtime.instanceengine.WorkflowInstanceEngine
import workflows4s.runtime.{WorkflowInstanceBase, WorkflowInstanceId}
import workflows4s.wio.*

class DbWorkflowInstance[Ctx <: WorkflowContext](
    val id: WorkflowInstanceId,
    baseWorkflow: ActiveWorkflow[Ctx],
    storage: WorkflowStorage[WCEvent[Ctx]],
    fEngine: WorkflowInstanceEngine[IO, Ctx],
    session: Session[IO],
    sessionLock: cats.effect.std.Semaphore[IO],
) extends WorkflowInstanceBase[IO, Ctx]
    with StrictLogging {

  override protected given fMonad: Monad[IO] = Monad[IO]

  override protected val engine: WorkflowInstanceEngine[IO, Ctx] = fEngine

  override protected def getWorkflow: IO[ActiveWorkflow[Ctx]] =
    storage
      .getEvents(session, id)
      .fold(baseWorkflow)((state, event) => engine.processEvent(state, event).unsafeRun())
      .compile
      .lastOrError

  override protected def persistEvent(event: WCEvent[Ctx]): IO[Unit] = storage.saveEvent(session, id, event)

  override protected def updateState(newState: ActiveWorkflow[Ctx]): IO[Unit] = Monad[IO].unit

  override protected def lockState[T](update: ActiveWorkflow[Ctx] => IO[T]): IO[T] =
    // A Skunk session does not allow nested transactions, and the same session may be shared by
    // several instances/fibers. Serialize transactional blocks per session so concurrent
    // lockState calls can't interleave BEGIN/COMMIT on the same connection.
    sessionLock.permit.use { _ =>
      session.transaction.use { _ =>
        storage.lockWorkflow(session, id) *> getWorkflow.flatMap(update)
      }
    }
}

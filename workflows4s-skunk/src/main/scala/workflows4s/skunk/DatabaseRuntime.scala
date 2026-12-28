package workflows4s.skunk

import cats.effect.IO
import cats.effect.kernel.Resource
import cats.effect.std.Semaphore
import skunk.Session
import workflows4s.runtime.instanceengine.WorkflowInstanceEngine
import workflows4s.runtime.{WorkflowInstance, WorkflowInstanceId, WorkflowRuntime}
import workflows4s.wio.WIO.Initial
import workflows4s.wio.{ActiveWorkflow, WCEvent, WCState, WorkflowContext}

/** Runtime backed by a shared PostgreSQL database via Skunk. Events are persisted per instance, and concurrent access is guarded by
  * [[WorkflowStorage.lockWorkflow]].
  *
  * The database connection is provided as a `Resource[IO, Session[IO]]`. Each created instance checks out a session from it for its lifetime.
  */
class DatabaseRuntime[Ctx <: WorkflowContext](
    val workflow: Initial[Ctx],
    initialState: WCState[Ctx],
    engine: WorkflowInstanceEngine[IO, Ctx],
    session: Resource[IO, Session[IO]],
    storage: WorkflowStorage[WCEvent[Ctx]],
    val templateId: String,
) extends WorkflowRuntime[IO, Ctx] {
  override def createInstance(id: String): IO[WorkflowInstance[IO, WCState[Ctx]]] =
    sessionLock.flatMap { lock =>
      session.allocated.map { case (s, _) =>
        val instanceId = WorkflowInstanceId(templateId, id)
        new DbWorkflowInstance[Ctx](instanceId, ActiveWorkflow(instanceId, workflow, initialState), storage, engine, s, lock)
      }
    }

  // Shared by all instances created from this runtime: a Skunk session does not allow nested
  // transactions, so transactional blocks must be serialized per session.
  private lazy val sessionLock: IO[Semaphore[IO]] = Semaphore[IO](1)
}

object DatabaseRuntime {
  def create[Ctx <: WorkflowContext](
      workflow: Initial[Ctx],
      initialState: WCState[Ctx],
      session: Resource[IO, Session[IO]],
      engine: WorkflowInstanceEngine[IO, Ctx],
      storage: WorkflowStorage[WCEvent[Ctx]],
      templateId: String, // this has to be explicit, as it will be saved in the database and has to be consistent across runtimes
  ): DatabaseRuntime[Ctx] =
    new DatabaseRuntime[Ctx](workflow, initialState, engine, session, storage, templateId)
}

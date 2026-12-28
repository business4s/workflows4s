package workflows4s.skunk

import cats.effect.IO
import cats.effect.kernel.Resource
import skunk.Session
import workflows4s.runtime.instanceengine.WorkflowInstanceEngine
import workflows4s.runtime.{WorkflowInstance, WorkflowInstanceId, WorkflowRuntime}
import workflows4s.wio.WIO.Initial
import workflows4s.wio.{ActiveWorkflow, WCEvent, WCState, WorkflowContext}

/** Runtime backed by a shared PostgreSQL database via Skunk. Events are persisted per instance, and concurrent access is guarded by
  * [[WorkflowStorage.lockWorkflow]].
  *
  * The connection source is a `Resource[IO, Session[IO]]`, typically a pool. A workflow instance holds no session: every operation leases one for its
  * duration and releases it afterwards, so creating instances does not consume connections.
  */
class DatabaseRuntime[Ctx <: WorkflowContext](
    val workflow: Initial[Ctx],
    initialState: WCState[Ctx],
    engine: WorkflowInstanceEngine[IO, Ctx],
    sessions: Resource[IO, Session[IO]],
    storage: WorkflowStorage[WCEvent[Ctx]],
    val templateId: String,
) extends WorkflowRuntime[IO, Ctx] {

  override def createInstance(id: String): IO[WorkflowInstance[IO, WCState[Ctx]]] = {
    val instanceId = WorkflowInstanceId(templateId, id)
    IO.pure(new DbWorkflowInstance[Ctx](instanceId, ActiveWorkflow(instanceId, workflow, initialState), storage, engine, sessions))
  }
}

object DatabaseRuntime {
  def create[Ctx <: WorkflowContext](
      workflow: Initial[Ctx],
      initialState: WCState[Ctx],
      sessions: Resource[IO, Session[IO]],
      engine: WorkflowInstanceEngine[IO, Ctx],
      storage: WorkflowStorage[WCEvent[Ctx]],
      templateId: String, // this has to be explicit, as it will be saved in the database and has to be consistent across runtimes
  ): DatabaseRuntime[Ctx] =
    new DatabaseRuntime[Ctx](workflow, initialState, engine, sessions, storage, templateId)
}

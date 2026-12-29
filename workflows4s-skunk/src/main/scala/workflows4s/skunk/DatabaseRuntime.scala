package workflows4s.skunk

import cats.effect.IO
import cats.effect.kernel.Resource
import cats.effect.unsafe.implicits.global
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
  *
  * Pass the same connection source to the registry and to the knocker upper the engine is built with: they share the runtime's [[OperationSession]],
  * so their database writes join the session the instance operation already holds instead of leasing a second one. See
  * [[DatabaseRuntime.createWithOperationSession]] for the construction order that makes that wiring possible.
  */
class DatabaseRuntime[Ctx <: WorkflowContext](
    val workflow: Initial[Ctx],
    initialState: WCState[Ctx],
    engine: WorkflowInstanceEngine[IO, Ctx],
    sessions: Resource[IO, Session[IO]],
    storage: WorkflowStorage[WCEvent[Ctx]],
    val templateId: String,
    operationSession: OperationSession,
) extends WorkflowRuntime[IO, Ctx] {

  override def createInstance(id: String): IO[WorkflowInstance[IO, WCState[Ctx]]] = {
    val instanceId = WorkflowInstanceId(templateId, id)
    IO.pure(
      new DbWorkflowInstance[Ctx](instanceId, ActiveWorkflow(instanceId, workflow, initialState), storage, engine, sessions, operationSession),
    )
  }
}

object DatabaseRuntime {

  /** Creates a runtime whose operations lease sessions from `sessions`. The returned [[OperationSession]] is shared with every instance of this
    * runtime; pass it to the registry and the knocker upper that share the same connection source, so their writes reuse the session of the running
    * operation.
    *
    * The engine is passed in ready-built, so this cannot build the sharing arrangement itself: a registering engine needs its registry during
    * construction, and that registry needs the same scope. Create the scope first and wire the participants yourself, then use the constructor
    * directly:
    *
    * {{{
    * for {
    *   operationSession <- OperationSession()
    *   registry         <- PostgresWorkflowRegistry(sessions = sessions, operationSession = Some(operationSession))
    *   engine            = WorkflowInstanceEngine.default[IO, Ctx](knockerUpper, registry)
    *   runtime           = new DatabaseRuntime[Ctx](workflow, initialState, engine, sessions, storage, templateId, operationSession)
    * } yield runtime
    * }}}
    */
  def createWithOperationSession[Ctx <: WorkflowContext](
      workflow: Initial[Ctx],
      initialState: WCState[Ctx],
      sessions: Resource[IO, Session[IO]],
      engine: WorkflowInstanceEngine[IO, Ctx],
      storage: WorkflowStorage[WCEvent[Ctx]],
      templateId: String,
  ): IO[(DatabaseRuntime[Ctx], OperationSession)] =
    OperationSession().map { operationSession =>
      (
        new DatabaseRuntime[Ctx](workflow, initialState, engine, sessions, storage, templateId, operationSession),
        operationSession,
      )
    }

  def create[Ctx <: WorkflowContext](
      workflow: Initial[Ctx],
      initialState: WCState[Ctx],
      sessions: Resource[IO, Session[IO]],
      engine: WorkflowInstanceEngine[IO, Ctx],
      storage: WorkflowStorage[WCEvent[Ctx]],
      templateId: String, // this has to be explicit, as it will be saved in the database and has to be consistent across runtimes
  ): DatabaseRuntime[Ctx] =
    createWithOperationSession(workflow, initialState, sessions, engine, storage, templateId).unsafeRunSync()._1
}

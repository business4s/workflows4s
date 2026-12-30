package workflows4s.skunk

import cats.effect.IO
import cats.effect.kernel.{Concurrent, Resource}
import skunk.Session
import workflows4s.runtime.instanceengine.WorkflowInstanceEngine
import workflows4s.runtime.{WorkflowInstance, WorkflowInstanceId, WorkflowRuntime}
import workflows4s.wio.WIO.Initial
import workflows4s.wio.{ActiveWorkflow, WCEvent, WCState, WorkflowContext}

/** Runtime backed by a shared PostgreSQL database via Skunk. Events are persisted per instance, and concurrent access is guarded by
  * [[WorkflowStorage.lockWorkflow]].
  *
  * The connection source is a `Resource[F, Session[F]]`, typically a pool. A workflow instance holds no session: every operation leases one for its
  * duration and releases it afterwards, so creating instances does not consume connections.
  *
  * The runtime is effect-polymorphic — `F` needs nothing but [[cats.effect.kernel.Concurrent]], and nothing in here is `IO`. The one exception is the
  * session handover: this module implements [[OperationSession]] for `IO` only, since carrying a lease per fiber needs a fiber-local and Cats Effect
  * generalizes fiber-locals for no other effect. Effects beyond `IO` therefore supply an [[OperationSession]] of their own.
  *
  * Pass the same connection source and the same [[OperationSession]] to the registry and the knocker upper the engine is built with: their database
  * writes then join the session the instance operation already holds instead of leasing a second one. See
  * [[DatabaseRuntime.createWithOperationSession]] for the construction order that makes that wiring possible.
  */
class DatabaseRuntime[F[_], Ctx <: WorkflowContext](
    val workflow: Initial[Ctx],
    initialState: WCState[Ctx],
    engine: WorkflowInstanceEngine[F, Ctx],
    sessions: Resource[F, Session[F]],
    storage: WorkflowStorage[F, WCEvent[Ctx]],
    val templateId: String,
    operationSession: OperationSession[F],
)(using F: Concurrent[F])
    extends WorkflowRuntime[F, Ctx] {

  override def createInstance(id: String): F[WorkflowInstance[F, WCState[Ctx]]] = {
    val instanceId = WorkflowInstanceId(templateId, id)
    Concurrent[F].pure(
      new DbWorkflowInstance[F, Ctx](instanceId, ActiveWorkflow(instanceId, workflow, initialState), storage, engine, sessions, operationSession),
    )
  }
}

object DatabaseRuntime {

  /** Creates a runtime for `IO` whose operations lease sessions from `sessions`, and hands out the [[OperationSession]] to share with the other
    * participants of that connection source.
    *
    * `IO`-only: the ambient session is carried in a fiber-local, which [[OperationSession]] implements for `IO` — and Cats Effect for no other
    * effect. Effects other than `IO` supply an [[OperationSession]] of their own and use [[create]].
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
    *   runtime           = new DatabaseRuntime[IO, Ctx](workflow, initialState, engine, sessions, storage, templateId, operationSession)
    * } yield runtime
    * }}}
    */
  def createWithOperationSession[Ctx <: WorkflowContext](
      workflow: Initial[Ctx],
      initialState: WCState[Ctx],
      sessions: Resource[IO, Session[IO]],
      engine: WorkflowInstanceEngine[IO, Ctx],
      storage: WorkflowStorage[IO, WCEvent[Ctx]],
      templateId: String,
  ): IO[(DatabaseRuntime[IO, Ctx], OperationSession[IO])] =
    OperationSession().map { operationSession =>
      (
        new DatabaseRuntime[IO, Ctx](workflow, initialState, engine, sessions, storage, templateId, operationSession),
        operationSession,
      )
    }

  def create[F[_], Ctx <: WorkflowContext](
      workflow: Initial[Ctx],
      initialState: WCState[Ctx],
      sessions: Resource[F, Session[F]],
      engine: WorkflowInstanceEngine[F, Ctx],
      storage: WorkflowStorage[F, WCEvent[Ctx]],
      templateId: String, // this has to be explicit, as it will be saved in the database and has to be consistent across runtimes
      operationSession: OperationSession[F],
  )(using F: Concurrent[F]): DatabaseRuntime[F, Ctx] =
    new DatabaseRuntime[F, Ctx](workflow, initialState, engine, sessions, storage, templateId, operationSession)

}

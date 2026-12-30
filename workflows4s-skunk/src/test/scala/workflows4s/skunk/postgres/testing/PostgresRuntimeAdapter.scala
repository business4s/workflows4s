package workflows4s.skunk.postgres.testing

import cats.Id
import cats.effect.kernel.{Concurrent, Resource}
import skunk.Session
import workflows4s.runtime.instanceengine.WorkflowInstanceEngine
import workflows4s.runtime.registry.InMemoryWorkflowRegistry
import workflows4s.runtime.{MappedWorkflowInstance, WorkflowInstance}
import workflows4s.skunk.postgres.PostgresWorkflowStorage
import workflows4s.skunk.{ByteCodec, DatabaseRuntime, OperationSession}
import workflows4s.testing.{RecordingKnockerUpper, TestClock, TestRuntimeAdapter}
import workflows4s.utils.StringUtils
import workflows4s.wio.*

type WorkflowId = String

class PostgresRuntimeAdapter[F[_]: Concurrent, Ctx <: WorkflowContext](
    sessions: Resource[F, Session[F]],
    eventCodec: ByteCodec[WCEvent[Ctx]],
    runSyncFn: [A] => F[A] => A,
    operationSession: OperationSession[F],
)(using ev: LiftWorkflowEffect[Ctx, F])
    extends TestRuntimeAdapter[F, Ctx] {

  override protected val knockerUpper: RecordingKnockerUpper[F] = new RecordingKnockerUpper[F]
  override val clock: TestClock                                 = TestClock()
  override val registry: InMemoryWorkflowRegistry[F]            = InMemoryWorkflowRegistry[F](clock)
  override val engine: WorkflowInstanceEngine[F, Ctx]           =
    WorkflowInstanceEngine.default(knockerUpper, registry, clock)
  override def runSync[A](fa: F[A]): A                          = runSyncFn(fa)

  type Actor = WorkflowInstance[Id, WCState[Ctx]]

  override def runWorkflow(
      workflow: WIO.Initial[Ctx],
      state: WCState[Ctx],
  ): Actor = {
    val storage = PostgresWorkflowStorage[F, WCEvent[Ctx]]()(using eventCodec)
    val runtime = DatabaseRuntime.create(workflow, state, sessions, engine, storage, "test", operationSession)
    val id      = StringUtils.randomAlphanumericString(12)

    MappedWorkflowInstance(runSyncFn(runtime.createInstance(id)), [t] => (x: F[t]) => runSyncFn(x))
  }

  override def recover(first: Actor): Actor = first // in this runtime there is no in-memory state, hence no recovery.

}

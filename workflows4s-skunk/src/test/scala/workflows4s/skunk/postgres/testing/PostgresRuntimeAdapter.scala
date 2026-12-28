package workflows4s.skunk.postgres.testing

import cats.Id
import cats.effect.{IO, Resource}
import skunk.Session
import workflows4s.runtime.instanceengine.WorkflowInstanceEngine
import workflows4s.runtime.registry.InMemoryWorkflowRegistry
import workflows4s.runtime.{MappedWorkflowInstance, WorkflowInstance}
import workflows4s.skunk.postgres.PostgresWorkflowStorage
import workflows4s.skunk.{ByteCodec, DatabaseRuntime}
import workflows4s.testing.{RecordingKnockerUpper, TestClock, TestRuntimeAdapter}
import workflows4s.utils.StringUtils
import workflows4s.wio.*

type WorkflowId = String

class PostgresRuntimeAdapter[Ctx <: WorkflowContext](
    sessions: Resource[IO, Session[IO]],
    eventCodec: ByteCodec[WCEvent[Ctx]],
    runSyncFn: [A] => IO[A] => A,
)(using ev: LiftWorkflowEffect[Ctx, IO])
    extends TestRuntimeAdapter[IO, Ctx] {

  override protected val knockerUpper: RecordingKnockerUpper[IO] = new RecordingKnockerUpper[IO]
  override val clock: TestClock                                  = TestClock()
  override val registry: InMemoryWorkflowRegistry[IO]            = InMemoryWorkflowRegistry[IO](clock)
  override val engine: WorkflowInstanceEngine[IO, Ctx]           =
    WorkflowInstanceEngine.default(knockerUpper, registry, clock)
  override def runSync[A](fa: IO[A]): A                          = runSyncFn(fa)

  type Actor = WorkflowInstance[Id, WCState[Ctx]]

  override def runWorkflow(
      workflow: WIO.Initial[Ctx],
      state: WCState[Ctx],
  ): Actor = {
    val storage = PostgresWorkflowStorage[WCEvent[Ctx]]()(using eventCodec)
    val runtime = DatabaseRuntime.create(workflow, state, sessions, engine, storage, "test")
    val id      = StringUtils.randomAlphanumericString(12)

    MappedWorkflowInstance(runSyncFn(runtime.createInstance(id)), [t] => (x: IO[t]) => runSyncFn(x))
  }

  override def recover(first: Actor): Actor = first // in this runtime there is no in-memory state, hence no recovery.

}

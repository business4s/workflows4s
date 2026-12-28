package workflows4s.skunk.postgres

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import org.scalatest.freespec.AnyFreeSpec
import skunk.*
import skunk.codec.all.int8
import skunk.implicits.*
import workflows4s.runtime.instanceengine.WorkflowInstanceEngine
import workflows4s.runtime.registry.WorkflowRegistry
import workflows4s.runtime.registry.WorkflowRegistry.ExecutionStatus
import workflows4s.skunk.{DatabaseRuntime, OperationSession}
import workflows4s.skunk.postgres.testing.{JavaSerdeEventCodec, PostgresRuntimeAdapter, PostgresSuite}
import workflows4s.testing.{RecordingKnockerUpper, WorkflowRuntimeTest}
import workflows4s.testing.matrix.*
import workflows4s.testing.matrix.LiftToIO.given
import workflows4s.wio.{ActiveWorkflow, TestCtx2, WCEvent, WorkflowContext}

import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.DurationInt
import scala.util.Try

class PostgresRuntimeTest extends AnyFreeSpec with PostgresSuite with WorkflowRuntimeTest.Suite with EffectMatrixTest {

  given zio.Runtime[Any] = zio.Runtime.default

  "DbWorkflowInstance" - {
    "should work for long-running IO" in {
      import TestCtx.*

      val wio: WIO.Initial = WIO
        .runIO[Any](_ => IO.sleep(1.second) *> IO(Event()))
        .handleEvent((_, _) => State())
        .done

      val storage = PostgresWorkflowStorage[WCEvent[Ctx]]()(using noopCodec(Event()))
      val engine  = WorkflowInstanceEngine.basic[IO, TestCtx.Ctx]()
      val runtime = DatabaseRuntime.create(wio, State(), sessionResource, engine, storage, "workflow")

      for {
        workflowInstance <- runtime.createInstance("1")
        // this used to throw due to leaked LiftIO
        _                <- workflowInstance.wakeup()
      } yield ()
    }

    "should not hold a session per created instance" in {
      import TestCtx.*

      val wio: WIO.Initial = WIO
        .runIO[Any](_ => IO(Event()))
        .handleEvent((_, _) => State())
        .done

      val storage = PostgresWorkflowStorage[WCEvent[Ctx]]()(using noopCodec(Event()))
      val engine  = WorkflowInstanceEngine.basic[IO, TestCtx.Ctx]()
      // A pool of a single connection: creating more instances than the pool size must not exhaust the pool,
      // because a handle never keeps its session.
      val runtime = DatabaseRuntime.create(wio, State(), pooledSessionResource(1), engine, storage, "workflow")

      (1 to 5).toList.traverse_(i => runtime.createInstance(s"$i").flatMap(_.wakeup()))
    }

    "should reuse the operation's session for registry writes" in {
      import TestCtx2.*
      import workflows4s.wio.TestState

      // A workflow with a timer: waking it up persists a `TimerStarted` event and then registers the instance
      // in the registry — both inside the same locked operation.
      val wio: WIO.Initial = WIO
        .await[TestState](1.second)
        .persistStartThrough(x => TimerStarted(x))(_.inner.at)
        .persistReleaseThrough(x => TimerReleased(x))(_.inner.at)
        .done
        .provideInput(TestState.empty)

      val storage = PostgresWorkflowStorage[WCEvent[Ctx]]()(using JavaSerdeEventCodec.get)

      // Counts the registry writes triggered by the operation, to prove the registering engine hook actually ran.
      val registryWrites = new AtomicInteger()

      // A pool of one shared by runtime and registry: if the registry leased its own session inside the locked
      // operation, it would wait forever for the session that operation already holds.
      for {
        operationSession <- OperationSession()
        postgresRegistry <- PostgresWorkflowRegistry(
                              sessions = pooledSessionResource(1),
                              pollInterval = 1.hour,
                              operationSession = Some(operationSession),
                            )
        countingAgent     = new WorkflowRegistry.Agent[IO] {
                              override def upsertInstance(inst: ActiveWorkflow[?], executionStatus: ExecutionStatus): IO[Unit] =
                                IO(registryWrites.incrementAndGet()) *> postgresRegistry.upsertInstance(inst, executionStatus)
                            }
        engine            = WorkflowInstanceEngine.default[IO, Ctx](RecordingKnockerUpper[IO], countingAgent)
        runtime          <- DatabaseRuntime
                              .createWithOperationSession(wio, TestState.empty, pooledSessionResource(1), engine, storage, "workflow")
                              .map(_._1)
        instance         <- runtime.createInstance("1")
        _                <- instance.wakeup()
        registryRows     <- withSession(_.unique(sql"select count(*) from workflow_registry".query(int8)))
      } yield {
        // The registry hook ran inside the operation and wrote through the operation's session.
        assert(registryWrites.get() > 0)
        assert(registryRows > 0)
      }
    }
  }

  private val ioRunSync: [A] => IO[A] => A = [A] => (fa: IO[A]) => fa.unsafeRunSync()

  "generic tests" - {
    workflowTests(new PostgresRuntimeAdapter[TestCtx2.Ctx](sessionResource, JavaSerdeEventCodec.get, ioRunSync))
  }

  "effect matrix" - {
    "IO" - {
      matrixTests(TestCtxIO)(new PostgresRuntimeAdapter[TestCtxIO.Ctx](sessionResource, JavaSerdeEventCodec.get, ioRunSync))
    }
    "Try" - {
      matrixTests(TestCtxTry)(new PostgresRuntimeAdapter[TestCtxTry.Ctx](sessionResource, JavaSerdeEventCodec.get, ioRunSync))
    }
    "Either" - {
      matrixTests(TestCtxEither)(new PostgresRuntimeAdapter[TestCtxEither.Ctx](sessionResource, JavaSerdeEventCodec.get, ioRunSync))
    }
    "Function0" - {
      matrixTests(TestCtxThunk)(new PostgresRuntimeAdapter[TestCtxThunk.Ctx](sessionResource, JavaSerdeEventCodec.get, ioRunSync))
    }
  }

  object TestCtx extends WorkflowContext {
    type Effect = cats.effect.IO
    case class State()
    case class Event()
  }

  def noopCodec[E](evt: E) = new workflows4s.skunk.ByteCodec[E] {
    override def write(event: E): Array[Byte]     = Array.empty
    override def read(bytes: Array[Byte]): Try[E] = scala.util.Success(evt)
  }
}

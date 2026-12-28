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

      val result = for {
        workflowInstance <- runtime.createInstance("1")
        // this used to throw due to leaked LiftIO
        _                <- workflowInstance.wakeup()
      } yield ()

      result.timeout(30.seconds).unsafeRunSync()
      succeed
    }

    "should not hold a session per created instance" in {
      import TestCtx.*

      val wio: WIO.Initial = WIO
        .runIO[Any](_ => IO(Event()))
        .handleEvent((_, _) => State())
        .done

      val storage = PostgresWorkflowStorage[WCEvent[Ctx]]()(using noopCodec(Event()))
      val engine  = WorkflowInstanceEngine.basic[IO, TestCtx.Ctx]()

      // Allocate the pool once, then pass the inner session resource to the runtime.
      val result = pooledSessionResource(1).use { sessionResource =>
        // A pool of a single connection: creating more instances than the pool size must not exhaust the pool,
        // because a handle never keeps its session.
        val runtime = DatabaseRuntime.create(wio, State(), sessionResource, engine, storage, "workflow")
        (1 to 5).toList.traverse_(i => runtime.createInstance(s"$i").flatMap(_.wakeup()))
      }

      result.timeout(30.seconds).unsafeRunSync()
      succeed
    }

    "should reuse the operation's session for registry writes" in {
      import TestCtx.*

      val wio: WIO.Initial = WIO
        .runIO[Any](_ => IO(Event()))
        .handleEvent((_, _) => State())
        .done

      val storage = PostgresWorkflowStorage[WCEvent[Ctx]]()(using noopCodec(Event()))

      // Counts the registry writes triggered by the operation, to prove the registering engine hook actually ran.
      val registryWrites = new AtomicInteger()

      // Allocate the pool once, then share the inner session resource between runtime and registry.
      val result = pooledSessionResource(1).use { sessionResource =>
        for {
          // Create one OperationSession shared by runtime and registry.
          operationSession <- OperationSession()
          postgresRegistry <- PostgresWorkflowRegistry(
                                sessions = sessionResource,
                                pollInterval = 1.hour,
                                operationSession = Some(operationSession),
                                keepFinished = true,
                              )
          countingAgent     = new WorkflowRegistry.Agent[IO] {
                                override def upsertInstance(inst: ActiveWorkflow[?], executionStatus: ExecutionStatus): IO[Unit] =
                                  IO(registryWrites.incrementAndGet()) *> postgresRegistry.upsertInstance(inst, executionStatus)
                              }
          engine            = WorkflowInstanceEngine.default[IO, Ctx](RecordingKnockerUpper[IO], countingAgent)
          // Construct the runtime directly with the shared OperationSession.
          runtime           = new DatabaseRuntime[Ctx](wio, State(), engine, sessionResource, storage, "workflow", operationSession)
          instance         <- runtime.createInstance("1")
          _                <- instance.wakeup()
          registryRows     <- withSession(_.unique(sql"select count(*) from workflow_registry".query(int8)))
        } yield {
          // The registry hook ran inside the operation and wrote through the operation's session.
          assert(registryWrites.get() > 0)
          assert(registryRows > 0)
        }
      }

      result.timeout(30.seconds).unsafeRunSync()
      succeed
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

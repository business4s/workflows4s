package workflows4s.skunk.postgres

import cats.effect.IO
import cats.effect.kernel.{Deferred, Resource}
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import org.scalatest.freespec.AnyFreeSpec
import skunk.*
import skunk.codec.all.int8
import skunk.implicits.*
import workflows4s.runtime.instanceengine.WorkflowInstanceEngine
import workflows4s.runtime.registry.{InMemoryWorkflowRegistry, WorkflowRegistry}
import workflows4s.runtime.registry.WorkflowRegistry.ExecutionStatus
import workflows4s.runtime.wakeup.KnockerUpper
import workflows4s.runtime.WorkflowInstanceId
import workflows4s.skunk.{DatabaseRuntime, DbWorkflowInstance, OperationSession, WorkflowStorage}
import workflows4s.skunk.postgres.testing.{JavaSerdeEventCodec, PostgresRuntimeAdapter, PostgresSuite, ZioTaskSupport}
import workflows4s.testing.{RecordingKnockerUpper, WorkflowRuntimeTest}
import workflows4s.testing.matrix.*
import workflows4s.testing.matrix.LiftToIO.given
import workflows4s.wio.{ActiveWorkflow, TestCtx2, WCEvent, WorkflowContext}
import zio.interop.catz.*

import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import scala.concurrent.duration.DurationInt
import scala.util.Try

class PostgresRuntimeTest extends AnyFreeSpec with PostgresSuite with WorkflowRuntimeTest.Suite with EffectMatrixTest {

  given zio.Runtime[Any] = zio.Runtime.default

  "DbWorkflowInstance" - {
    "should work for long-running IO" in {
      import TestCtx.*

      val wio: WIO.Initial = WIO
        .runIO[Any](_ => IO.sleep(1.second) *> IO(Done()))
        .handleEvent((_, _) => State())
        .done

      val storage = PostgresWorkflowStorage[IO, WCEvent[Ctx]]()(using noopCodec(Done()))
      val engine  = WorkflowInstanceEngine.basic[IO, TestCtx.Ctx]()
      val runtime = DatabaseRuntime.create(wio, State(), sessionResource, engine, storage, "workflow", operationSession)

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
        .runIO[Any](_ => IO(Done()))
        .handleEvent((_, _) => State())
        .done

      val storage = PostgresWorkflowStorage[IO, WCEvent[Ctx]]()(using noopCodec(Done()))
      val engine  = WorkflowInstanceEngine.basic[IO, TestCtx.Ctx]()

      // Allocate the pool once, then pass the inner session resource to the runtime.
      val result = pooledSessionResource(1).use { sessionResource =>
        // A pool of a single connection: creating more instances than the pool size must not exhaust the pool,
        // because a handle never keeps its session.
        val runtime = DatabaseRuntime.create(wio, State(), sessionResource, engine, storage, "workflow", operationSession)
        (1 to 5).toList.traverse_(i => runtime.createInstance(s"$i").flatMap(_.wakeup()))
      }

      result.timeout(30.seconds).unsafeRunSync()
      succeed
    }

    "should not report success when a swallowed hook error failed the transaction" in {
      import TestCtx.*

      // A timer transition moves `wakeupAt`, so WakingWorkflowInstanceEngine registers the wakeup through the
      // knocker upper while the runtime holds the operation's session.
      val timer = WIO
        .await[State](java.time.Duration.ofSeconds(1))
        .persistStartThrough(x => TimerStarted(x.at))(_.at)
        .persistReleaseThrough(x => TimerReleased(x.at))(_.at)
        .done

      val wio: WIO.Initial = WIO
        .runIO[Any](_ => IO(Done()))
        .handleEvent((_, _) => State())
        .done
        .>>>(timer)

      val storage = PostgresWorkflowStorage[IO, WCEvent[Ctx]]()(using noopCodec(Done()))

      // Pool of one, with an in-memory registry so that only the wakeup participant talks to the database.
      // Its registration fails with a real database error, which aborts the shared transaction — and
      // WakingWorkflowInstanceEngine logs that error and continues.
      val result = pooledSessionResource(1).use { sessionResource =>
        for {
          operationSession <- OperationSession()
          failingKnocker    = new KnockerUpper.Agent[IO] {
                                override def updateWakeup(id: WorkflowInstanceId, at: Option[Instant]): IO[Unit] =
                                  operationSession.use(sessionResource) { (session, _) =>
                                    session.execute(sql"select * from no_such_table_xyz".query(int8)).void
                                  }
                              }
          registry          = new InMemoryWorkflowRegistry[IO]()
          engine            = WorkflowInstanceEngine.default[IO, Ctx](failingKnocker, registry)
          // A dedicated template, so this test does not replay events other tests left in the shared journal.
          runtime           = new DatabaseRuntime[IO, Ctx](wio, State(), engine, sessionResource, storage, "swallowed-hook-error", operationSession)
          instance         <- runtime.createInstance("1")
          // The event is rolled back with the failed transaction, so the operation must fail instead of looking successful.
          outcome          <- instance.wakeup().attempt
          persisted        <-
            withSession(
              _.unique(sql"select count(*) from workflow_journal where template_id = ${skunk.codec.all.text}".query(int8))("swallowed-hook-error"),
            )
        } yield {
          assert(outcome.isLeft, s"expected a failure, got $outcome")
          assert(persisted == 0, s"expected the rolled back event to be gone, found $persisted")
        }
      }

      result.timeout(30.seconds).unsafeRunSync()
      succeed
    }

    "should reuse the operation's session for registry writes" in {
      import TestCtx.*

      val wio: WIO.Initial = WIO
        .runIO[Any](_ => IO(Done()))
        .handleEvent((_, _) => State())
        .done

      val storage = PostgresWorkflowStorage[IO, WCEvent[Ctx]]()(using noopCodec(Done()))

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
          runtime           = new DatabaseRuntime[IO, Ctx](wio, State(), engine, sessionResource, storage, "workflow", operationSession)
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

    "should lock the instance when an event is written without an operation" in {
      import TestCtx.*

      val wio: WIO.Initial = WIO
        .runIO[Any](_ => IO(Done()))
        .handleEvent((_, _) => State())
        .done

      val storage = PostgresWorkflowStorage[IO, WCEvent[Ctx]]()(using noopCodec(Done()))
      val id      = WorkflowInstanceId("unlocked-write", "1")

      // An event written by a callback that inherited a lease and outlives its operation runs in a transaction of its own. It still has to hold the
      // instance lock: one without it can be appended to by another operation of the same instance at the same time.
      val result: IO[(Option[Throwable], Long)] = pooledSessionResource(2).use { sessions =>
        val instance = new LateWriteInstance(id, ActiveWorkflow(id, wio, State()), storage, sessions)

        for {
          lockHeld  <- Deferred[IO, Unit]
          release   <- Deferred[IO, Unit]
          // Another transaction holds the instance lock, the way a concurrent operation on the same instance does.
          holder    <- sessions
                         .use(session => session.transaction.use(_ => storage.lockWorkflow(session, id) *> lockHeld.complete(()) *> release.get))
                         .start
          _         <- lockHeld.get
          outcome   <- instance.writeWithoutOperation(Done()).attempt
          _         <- release.complete(())
          _         <- holder.join.void
          persisted <- withSession(
                         _.unique(sql"select count(*) from workflow_journal where template_id = ${skunk.codec.all.text}".query(int8))(id.templateId),
                       )
        } yield (outcome.swap.toOption, persisted)
      }

      val (failure, persisted) = result.timeout(30.seconds).unsafeRunSync()
      // Without the lock of the operation, the write would have gone through next to the holder; it has to fail instead and leave nothing behind.
      assert(failure.isDefined, s"expected the write to fail while the instance is locked, got $failure")
      assert(persisted == 0, s"expected no persisted event, found $persisted")
    }

    "should work for a schema-qualified table name" in {
      import TestCtx.*

      // The journal table does not have to live in a schema on the session's search path. Handing `reporting.workflow_journal`
      // to skunk's `Identifier` as a whole would quote the complete string as one relation name, so the table would not resolve.
      val setup: List[Command[Void]] = List(
        sql"create schema if not exists reporting".command,
        sql"drop table if exists reporting.workflow_journal".command,
        sql"create table reporting.workflow_journal (event_id serial primary key, template_id text not null, instance_id text not null, event_data bytea not null, created_at timestamp not null default current_timestamp)".command,
      )
      withSession(session => setup.traverse_(session.execute(_).void)).timeout(30.seconds).unsafeRunSync()

      val wio: WIO.Initial = WIO
        .runIO[Any](_ => IO(Done()))
        .handleEvent((_, _) => State())
        .done

      val storage = PostgresWorkflowStorage[IO, WCEvent[Ctx]](tableName = "reporting.workflow_journal")(using noopCodec(Done()))
      val engine  = WorkflowInstanceEngine.basic[IO, TestCtx.Ctx]()
      val runtime = DatabaseRuntime.create(wio, State(), sessionResource, engine, storage, "workflow", operationSession)

      val result = for {
        workflowInstance <- runtime.createInstance("1")
        _                <- workflowInstance.wakeup()
        rows             <- withSession(_.unique(sql"select count(*) from reporting.workflow_journal".query(int8)))
        _                <- IO(assert(rows > 0))
      } yield ()

      result.timeout(30.seconds).unsafeRunSync()
      succeed
    }
  }

  private val ioRunSync: [A] => IO[A] => A = [A] => (fa: IO[A]) => fa.unsafeRunSync()

  "generic tests" - {
    workflowTests(new PostgresRuntimeAdapter[IO, TestCtx2.Ctx](sessionResource, JavaSerdeEventCodec.get, ioRunSync, operationSession))
  }

  "effect matrix" - {
    "IO" - {
      matrixTests(TestCtxIO)(new PostgresRuntimeAdapter[IO, TestCtxIO.Ctx](sessionResource, JavaSerdeEventCodec.get, ioRunSync, operationSession))
    }
    "Try" - {
      matrixTests(TestCtxTry)(new PostgresRuntimeAdapter[IO, TestCtxTry.Ctx](sessionResource, JavaSerdeEventCodec.get, ioRunSync, operationSession))
    }
    "Either" - {
      matrixTests(TestCtxEither)(
        new PostgresRuntimeAdapter[IO, TestCtxEither.Ctx](sessionResource, JavaSerdeEventCodec.get, ioRunSync, operationSession),
      )
    }
    "Function0" - {
      matrixTests(TestCtxThunk)(
        new PostgresRuntimeAdapter[IO, TestCtxThunk.Ctx](sessionResource, JavaSerdeEventCodec.get, ioRunSync, operationSession),
      )
    }
    "ZIO Task" - {
      // The runtime is effect-polymorphic; this is the proof that it actually runs in an effect other than IO.
      val rt = zio.Runtime.default
      matrixTests(TestCtxZIO)(
        new PostgresRuntimeAdapter[zio.Task, TestCtxZIO.Ctx](
          taskSessionResource,
          JavaSerdeEventCodec.get,
          [A] => (fa: zio.Task[A]) => zio.Unsafe.unsafe { implicit unsafe => rt.unsafe.run(fa).getOrThrow() },
          ZioTaskSupport.operationSession,
        ),
      )
    }
  }

  /** Sessions for the `ZIO Task` run: a pool of one, like the `IO` one above. */
  private def taskSessionResource: Resource[zio.Task, skunk.Session[zio.Task]] = {
    import ZioTaskSupport.{taskConsole, taskNetwork}
    given org.typelevel.otel4s.trace.TracerProvider[zio.Task]  = org.typelevel.otel4s.trace.TracerProvider.noop[zio.Task]
    given org.typelevel.otel4s.metrics.MeterProvider[zio.Task] = org.typelevel.otel4s.metrics.MeterProvider.noop[zio.Task]
    builderFor[zio.Task].single
  }

  /** An instance whose event can be written without an operation running, the way a callback does once the operation whose lease it inherited is
    * over.
    */
  private class LateWriteInstance(
      instanceId: WorkflowInstanceId,
      activeWorkflow: ActiveWorkflow[TestCtx.Ctx],
      journal: WorkflowStorage[IO, WCEvent[TestCtx.Ctx]],
      source: Resource[IO, Session[IO]],
  ) extends DbWorkflowInstance[IO, TestCtx.Ctx](
        instanceId,
        activeWorkflow,
        journal,
        WorkflowInstanceEngine.basic[IO, TestCtx.Ctx](),
        source,
        operationSession,
      ) {

    def writeWithoutOperation(event: TestCtx.Done): IO[Unit] = persistEvent(event)

  }

  object TestCtx extends WorkflowContext {
    type Effect = cats.effect.IO
    sealed trait Event
    case class State()
    case class Done()                     extends Event
    case class TimerStarted(at: Instant)  extends Event
    case class TimerReleased(at: Instant) extends Event
  }

  def noopCodec[E](evt: E) = new workflows4s.skunk.ByteCodec[E] {
    override def write(event: E): Array[Byte]     = Array.empty
    override def read(bytes: Array[Byte]): Try[E] = scala.util.Success(evt)
  }
}

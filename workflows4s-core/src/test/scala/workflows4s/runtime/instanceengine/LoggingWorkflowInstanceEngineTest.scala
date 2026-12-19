package workflows4s.runtime.instanceengine

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import org.slf4j.{LoggerFactory, MDC}
import workflows4s.runtime.WorkflowInstanceId
import workflows4s.testing.{TestClock, TestUtils}
import workflows4s.wio.*
import workflows4s.wio.internal.WakeupResult

import java.util.concurrent.{ConcurrentLinkedQueue, Executors}
import scala.concurrent.ExecutionContext
import scala.jdk.CollectionConverters.*

class LoggingWorkflowInstanceEngineTest extends AnyFreeSpec with Matchers {

  import LoggingWorkflowInstanceEngineTest.*

  "LoggingWorkflowInstanceEngine" - {

    "leaves the caller's MDC entries in place" in {
      val engine = new LoggingWorkflowInstanceEngine(base)
      onOneThread {
        for {
          _     <- IO(MDC.put("request_id", "r-1"))
          _     <- engine.queryState(workflow)
          after <- IO(Option(MDC.get("request_id")))
        } yield after
      } shouldBe Some("r-1")
    }

    "leaves no workflow ids on the thread when a call is cancelled" in {
      val cancelled = new DelegatingWorkflowInstanceEngine[IO, TestCtx2.Ctx] {
        protected val delegate: WorkflowInstanceEngine[IO, TestCtx2.Ctx]                           = base
        override def queryState(workflow: ActiveWorkflow[TestCtx2.Ctx]): IO[WCState[TestCtx2.Ctx]] = IO.canceled *> IO.never
      }
      val engine    = new LoggingWorkflowInstanceEngine(cancelled)
      onOneThread {
        engine.queryState(workflow).start.flatMap(_.join) *> IO(Option(MDC.get("workflow_instance_id")))
      } shouldBe None
    }

    "writes the workflow ids on the lines of the effect a wakeup returns" in {
      val failing = new DelegatingWorkflowInstanceEngine[IO, TestCtx2.Ctx] {
        protected val delegate: WorkflowInstanceEngine[IO, TestCtx2.Ctx]                                                = base
        override def triggerWakeup(workflow: ActiveWorkflow[TestCtx2.Ctx]): IO[WakeupResult[IO, WCEvent[TestCtx2.Ctx]]] =
          IO.pure(WakeupResult.Processed(IO.raiseError(new RuntimeException("boom"))))
      }
      val engine  = new LoggingWorkflowInstanceEngine(failing)
      val lines   = capturingLines {
        onOneThread {
          engine.triggerWakeup(workflow).flatMap {
            case WakeupResult.Processed(effect) => effect.attempt.void
            case WakeupResult.Noop()            => IO.unit
          }
        }
      }
      val failure = lines.filter(_.message == "wakeupEffect failed")
      failure.map(_.mdc.get("workflow_instance_id")) shouldBe List(Some("instance-1"))
    }
  }
}

object LoggingWorkflowInstanceEngineTest {

  private val base: WorkflowInstanceEngine[IO, TestCtx2.Ctx] =
    WorkflowInstanceEngine.builder[IO](new TestClock()).withoutWakeUps.withoutRegistering.withGreedyEvaluation.withoutLogging.get[TestCtx2.Ctx]

  private val workflow: ActiveWorkflow[TestCtx2.Ctx] =
    ActiveWorkflow(WorkflowInstanceId("template-1", "instance-1"), TestUtils.pure._2.provideInput(TestState.empty), TestState.empty)

  /** Runs `program` on a single thread, so the MDC it reads is the one the engine wrote to. */
  private def onOneThread[A](program: IO[A]): A = {
    val executor = Executors.newSingleThreadExecutor()
    try program.evalOn(ExecutionContext.fromExecutor(executor)).unsafeRunSync()
    finally executor.shutdown()
  }

  final case class Line(message: String, mdc: Map[String, String])

  /** The engine's log lines written while `run` runs, each with the MDC it was written with. */
  private def capturingLines(run: => Unit): List[Line] = {
    val lines    = new ConcurrentLinkedQueue[Line]()
    val appender = new AppenderBase[ILoggingEvent] {
      override def append(event: ILoggingEvent): Unit = {
        lines.add(Line(event.getFormattedMessage, event.getMDCPropertyMap.asScala.toMap)): Unit
      }
    }
    val logger   = LoggerFactory.getILoggerFactory match {
      case context: LoggerContext => context.getLogger(classOf[LoggingWorkflowInstanceEngine[?, ?]].getName)
      case other                  => throw new IllegalStateException(s"The tests log through logback, not ${other.getClass.getName}")
    }
    appender.start()
    logger.addAppender(appender)
    try run
    finally {
      logger.detachAppender(appender)
      appender.stop()
    }
    lines.asScala.toList
  }
}

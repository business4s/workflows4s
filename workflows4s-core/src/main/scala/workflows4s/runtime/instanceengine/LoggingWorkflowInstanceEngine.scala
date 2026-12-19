package workflows4s.runtime.instanceengine

import cats.MonadThrow
import cats.syntax.all.*
import com.typesafe.scalalogging.StrictLogging
import org.slf4j.MDC
import workflows4s.runtime.instanceengine.WorkflowInstanceEngine.PostExecCommand
import workflows4s.wio.internal.WakeupResult.ProcessingResult
import workflows4s.wio.model.WIOExecutionProgress
import workflows4s.wio.*
import workflows4s.wio.internal.{SignalResult, WakeupResult, WeakSync}

class LoggingWorkflowInstanceEngine[F[_]: MonadThrow, Ctx <: WorkflowContext](
    override protected val delegate: WorkflowInstanceEngine[F, Ctx],
) extends DelegatingWorkflowInstanceEngine[F, Ctx]
    with StrictLogging {

  import LoggingWorkflowInstanceEngine.*

  private def logF(workflow: ActiveWorkflow[Ctx])(body: => Unit): F[Unit] = WeakSync.delay[F](withMDC(workflow)(body))

  override def queryState(workflow: ActiveWorkflow[Ctx]): F[WCState[Ctx]] = {
    (logF(workflow)(logger.trace(s"[${workflow.id}] queryState()")) *>
      delegate
        .queryState(workflow)
        .flatTap(state => logF(workflow)(logger.trace(s"[${workflow.id}] queryState → $state")))
        .onError(e => logF(workflow)(logger.error(s"[${workflow.id}] queryState failed", e))))
  }

  override def getProgress(workflow: ActiveWorkflow[Ctx]): F[WIOExecutionProgress[WCState[Ctx]]] = {
    (logF(workflow)(logger.trace(s"[${workflow.id}] getProgress()")) *>
      delegate
        .getProgress(workflow)
        .flatTap(prog => logF(workflow)(logger.trace(s"[${workflow.id}] getProgress → $prog")))
        .onError(e => logF(workflow)(logger.error(s"[${workflow.id}] getProgress failed", e))))
  }

  override def getExpectedSignals(
      workflow: ActiveWorkflow[Ctx],
      includeRedeliverable: Boolean = false,
  ): F[List[SignalDef[?, ?]]] = {
    (logF(workflow)(logger.trace(s"[${workflow.id}] getExpectedSignals(includeRedeliverable=$includeRedeliverable)")) *>
      delegate
        .getExpectedSignals(workflow, includeRedeliverable)
        .flatTap(signals => logF(workflow)(logger.trace(s"[${workflow.id}] getExpectedSignals → [${signals.map(_.name).mkString(", ")}]")))
        .onError(e => logF(workflow)(logger.error(s"[${workflow.id}] getExpectedSignals failed", e))))
  }

  override def triggerWakeup(
      workflow: ActiveWorkflow[Ctx],
  ): F[WakeupResult[F, WCEvent[Ctx]]] = {
    (logF(workflow)(logger.debug(s"[${workflow.id}] triggerWakeup()")) *>
      delegate
        .triggerWakeup(workflow)
        .flatMap({
          case WakeupResult.Noop()            =>
            logF(workflow)(logger.trace("⤷ Nothing to execute")).as(WakeupResult.Noop(): WakeupResult[F, WCEvent[Ctx]])
          case WakeupResult.Processed(result) =>
            WakeupResult
              .Processed(
                logF(workflow)(logger.trace(s"[${workflow.id}] ⤷ wakeupEffect starting")) *>
                  result
                    .flatTap({
                      case ProcessingResult.Proceeded(event)     =>
                        logF(workflow)(logger.debug(s"[${workflow.id}] ⤷ wakeupEffect returned event: $event"))
                      case ProcessingResult.Failed(retry, event) =>
                        logF(workflow)(logger.debug(s"[${workflow.id}] ⤷ wakeupEffect failed with retry at $retry, event: $event"))
                    })
                    .onError(e => logF(workflow)(logger.error("wakeupEffect failed", e))),
              )
              .pure[F]
        })
        .onError(e => logF(workflow)(logger.error(s"[${workflow.id}] triggerWakeup failed", e))))
  }

  override def handleSignal[Req, Resp](
      workflow: ActiveWorkflow[Ctx],
      signalDef: SignalDef[Req, Resp],
      req: Req,
  ): F[SignalResult[F, WCEvent[Ctx], Resp]] = {
    (logF(workflow)(logger.debug(s"[${workflow.id}] handleSignal(${signalDef.name}, $req)")) *>
      delegate
        .handleSignal(workflow, signalDef, req)
        .flatMap({
          case SignalResult.Processed(resultIO) =>
            logF(workflow)(logger.debug(s"[${workflow.id}] handleSignal → effect returned"))
              .as(
                SignalResult.Processed(
                  logF(workflow)(logger.trace(s"[${workflow.id}] ⤷ handleSignalEffect start")) *>
                    resultIO
                      .flatTap(result =>
                        logF(workflow)(logger.debug(s"[${workflow.id}] ⤷ handleSignalEffect result: event=${result.event}, resp=${result.response}")),
                      )
                      .onError(e => logF(workflow)(logger.error("handleSignalEffect failed", e))),
                ),
              )
          case SignalResult.Redelivered(resp)   =>
            logF(workflow)(logger.debug(s"[${workflow.id}] handleSignal → redelivered signal(${signalDef.name}), resp=$resp")) *>
              (SignalResult.Redelivered(resp): SignalResult[F, WCEvent[Ctx], Resp]).pure[F]
          case SignalResult.UnexpectedSignal()  =>
            logF(workflow)(logger.warn(s"[${workflow.id}] handleSignal → unexpected signal(${signalDef.name})")) *>
              (SignalResult.UnexpectedSignal(): SignalResult[F, WCEvent[Ctx], Resp]).pure[F]
        })
        .onError(e => logF(workflow)(logger.error(s"[${workflow.id}] handleSignal failed for ${signalDef.name}", e))))
  }

  override def handleEvent(
      workflow: ActiveWorkflow[Ctx],
      event: WCEvent[Ctx],
  ): Thunk[Option[ActiveWorkflow[Ctx]]] = {
    (Thunk(withMDC(workflow)(logger.debug(s"[${workflow.id}] handleEvent(event = $event)"))) *>
      delegate
        .handleEvent(workflow, event)
        .flatMap {
          case Some(newWf) => Thunk(withMDC(workflow)(logger.debug(s"[${workflow.id}] handleEvent → new state"))) *> Thunk.pure(Some(newWf))
          case None        => Thunk(withMDC(workflow)(logger.warn(s"[${workflow.id}] handleEvent → no state change"))) *> Thunk.pure(None)
        }
        .onError(e => Thunk(withMDC(workflow)(logger.error(s"[${workflow.id}] handleEvent failed", e)))))
  }

  override def onStateChange(
      oldState: ActiveWorkflow[Ctx],
      newState: ActiveWorkflow[Ctx],
  ): F[Set[PostExecCommand]] = {
    (logF(oldState)(logger.debug(s"""[${oldState.id}] onStateChange:
                                    |old state: ${oldState.liveState}
                                    |new state: ${newState.liveState}""".stripMargin)) *>
      delegate
        .onStateChange(oldState, newState)
        .flatTap(cmds => logF(oldState)(logger.trace(s"[${oldState.id}] onStateChange → commands: $cmds")))
        .onError(e => logF(oldState)(logger.error(s"[${oldState.id}] onStateChange failed", e))))
  }

  /** Runs `body` with the workflow's ids in the MDC, then puts back what the MDC held before. The ids are set and removed around each log call, on
    * the thread that makes it: `F` may move a call between threads, and may cancel it, so ids set for a whole call would stay on whichever thread it
    * started on and label whatever that thread logs next.
    */
  private def withMDC[A](workflow: ActiveWorkflow[Ctx])(body: => A): A = {
    val previous = MdcKeys.map(key => key -> Option(MDC.get(key)))
    MDC.put(InstanceIdKey, workflow.id.instanceId)
    MDC.put(TemplateIdKey, workflow.id.templateId)
    try body
    finally previous.foreach((key, value) => value.fold(MDC.remove(key))(MDC.put(key, _)))
  }

}

object LoggingWorkflowInstanceEngine {
  private val InstanceIdKey: String = "workflow_instance_id"
  private val TemplateIdKey: String = "workflow_template_id"

  private val MdcKeys = List(InstanceIdKey, TemplateIdKey)
}

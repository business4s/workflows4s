package workflows4s.skunk

import cats.Monad
import cats.effect.IO
import cats.effect.kernel.Resource
import com.typesafe.scalalogging.StrictLogging
import skunk.{Session, Transaction}
import skunk.data.TransactionStatus
import workflows4s.runtime.instanceengine.WorkflowInstanceEngine
import workflows4s.runtime.{WorkflowInstanceBase, WorkflowInstanceId}
import workflows4s.wio.*

/** Workflow instance that holds no database connection of its own. Every operation leases a session from `sessions` for the duration of that
  * operation and gives it back afterwards, so a pooled session resource is never exhausted by the number of created handles.
  *
  * The session is scoped to the operation via [[OperationSession]], not kept in a mutable field, so concurrent operations on the same handle cannot
  * observe each other's session. Everything that runs inside an operation — lock, replay, event persistence, and database-backed engine hooks such as
  * registry or wakeup updates — reuses that one session and its transaction. That keeps an operation in a single transaction: an event written by
  * `persistEvent` is rolled back together with the operation if a later step fails.
  */
class DbWorkflowInstance[Ctx <: WorkflowContext](
    val id: WorkflowInstanceId,
    baseWorkflow: ActiveWorkflow[Ctx],
    storage: WorkflowStorage[WCEvent[Ctx]],
    fEngine: WorkflowInstanceEngine[IO, Ctx],
    sessions: Resource[IO, Session[IO]],
    operationSession: OperationSession,
) extends WorkflowInstanceBase[IO, Ctx]
    with StrictLogging {

  override protected given fMonad: Monad[IO] = Monad[IO]

  override protected val engine: WorkflowInstanceEngine[IO, Ctx] = fEngine

  private def withSession[T](f: Session[IO] => IO[T]): IO[T] =
    operationSession.use(sessions)((session, _) => f(session))

  override protected def getWorkflow: IO[ActiveWorkflow[Ctx]] =
    withSession { session =>
      storage
        .getEvents(session, id)
        .fold(baseWorkflow)((state, event) => engine.processEvent(state, event).unsafeRun())
        .compile
        .lastOrError
    }

  override protected def persistEvent(event: WCEvent[Ctx]): IO[Unit] =
    withSession(session => storage.saveEvent(session, id, event))

  override protected def updateState(newState: ActiveWorkflow[Ctx]): IO[Unit] = Monad[IO].unit

  override protected def lockState[T](update: ActiveWorkflow[Ctx] => IO[T]): IO[T] =
    // Lock, replay and all writes of one operation run in a single transaction on the session [[OperationSession]] leases
    // for us. The transaction-level advisory lock is released together with that transaction, i.e. before the session
    // goes back to the pool.
    //
    // Opening the transaction here instead would break nested operations: one that runs inside another operation of the
    // same fiber already holds a session that is inside a transaction, and Skunk rejects a second acquisition with
    // "Nested transactions are not allowed.".
    operationSession.use(sessions) { (session, transaction) =>
      (storage.lockWorkflow(session, id) *> getWorkflow.flatMap(update)).flatTap(_ => ensurePersisted(transaction))
    }

  // Engine hooks are allowed to swallow a database error — `WakingWorkflowInstanceEngine` logs a failing `updateWakeup`
  // and continues. The swallowed error still leaves the transaction in the failed state, so the commit that follows is
  // replaced by a rollback and the caller would see a success although the event never reached the database. Fail instead.
  private def ensurePersisted(transaction: Transaction[IO]): IO[Unit] =
    transaction.status.flatMap(status => IO.raiseWhen(status == TransactionStatus.Failed)(WorkflowOperationFailed(id)))

}

/** Raised when an operation would otherwise report success although its transaction was rolled back. */
final case class WorkflowOperationFailed(id: WorkflowInstanceId)
    extends RuntimeException(
      s"Operation on ${id.templateId}/${id.instanceId} failed: a database error was swallowed while the operation ran, so its transaction was rolled back",
    )

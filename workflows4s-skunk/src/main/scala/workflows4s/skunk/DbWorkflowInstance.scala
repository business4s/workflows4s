package workflows4s.skunk

import cats.syntax.all.*
import cats.Monad
import cats.effect.kernel.{Concurrent, Resource}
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
class DbWorkflowInstance[F[_], Ctx <: WorkflowContext](
    val id: WorkflowInstanceId,
    baseWorkflow: ActiveWorkflow[Ctx],
    storage: WorkflowStorage[F, WCEvent[Ctx]],
    fEngine: WorkflowInstanceEngine[F, Ctx],
    sessions: Resource[F, Session[F]],
    operationSession: OperationSession[F],
)(using F: Concurrent[F])
    extends WorkflowInstanceBase[F, Ctx]
    with StrictLogging {

  override protected given fMonad: Monad[F] = F

  override protected val engine: WorkflowInstanceEngine[F, Ctx] = fEngine

  private def withSession[T](f: Session[F] => F[T]): F[T] =
    operationSession.use(sessions)((session, _) => f(session))

  override protected def getWorkflow: F[ActiveWorkflow[Ctx]] =
    withSession { session =>
      storage
        .getEvents(session, id)
        .fold(baseWorkflow)((state, event) => engine.processEvent(state, event).unsafeRun())
        .compile
        .lastOrError
    }

  override protected def persistEvent(event: WCEvent[Ctx]): F[Unit] =
    withSession { session =>
      // Take the instance lock for the write. Inside an operation this re-acquires the lock the operation already holds on the same transaction,
      // which Postgres allows; outside one it locks for itself, so an event never lands in a transaction that another operation can race with.
      // That case is not hypothetical: a callback that inherits the lease of an operation and keeps writing after that operation has ended finds
      // its lease invalid, and the transaction opened for it would otherwise be unlocked — letting two operations append to one instance at once.
      storage.lockWorkflow(session, id) *> storage.saveEvent(session, id, event)
    }

  override protected def updateState(newState: ActiveWorkflow[Ctx]): F[Unit] = Monad[F].unit

  override protected def lockState[T](update: ActiveWorkflow[Ctx] => F[T]): F[T] =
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
  private def ensurePersisted(transaction: Transaction[F]): F[Unit] =
    transaction.status.flatMap(status => if status == TransactionStatus.Failed then F.raiseError(WorkflowOperationFailed(id)) else F.unit)

}

/** Raised when an operation would otherwise report success although its transaction was rolled back. */
final case class WorkflowOperationFailed(id: WorkflowInstanceId)
    extends RuntimeException(
      s"Operation on ${id.templateId}/${id.instanceId} failed: a database error was swallowed while the operation ran, so its transaction was rolled back",
    )

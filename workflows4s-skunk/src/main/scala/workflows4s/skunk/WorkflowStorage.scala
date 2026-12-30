package workflows4s.skunk

import skunk.Session
import workflows4s.runtime.WorkflowInstanceId

/** Database-level event storage and locking for PostgreSQL. Events are persisted per instance, and concurrent access is guarded by [[lockWorkflow]]
  * using transaction-level advisory locks.
  *
  * Every operation runs on the session it is handed, which the caller leases — usually the session of the workflow operation that is currently
  * running (see [[OperationSession]]). The storage is effect-polymorphic: it holds no `IO` of its own, so the same queries serve any `F` that a
  * [[skunk.Session]] can be built for.
  */
trait WorkflowStorage[F[_], Event] {

  def getEvents(session: Session[F], id: WorkflowInstanceId): fs2.Stream[F, Event]
  def saveEvent(session: Session[F], id: WorkflowInstanceId, event: Event): F[Unit]

  /** Acquires an exclusive transaction-level advisory lock for the given workflow instance. Must be called within a transaction; the lock is released
    * when the transaction ends. This prevents concurrent processing of events for the same instance.
    */
  def lockWorkflow(session: Session[F], id: WorkflowInstanceId): F[Unit]

}

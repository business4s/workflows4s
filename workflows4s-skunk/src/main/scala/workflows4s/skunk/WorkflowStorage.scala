package workflows4s.skunk

import cats.effect.IO
import skunk.Session
import workflows4s.runtime.WorkflowInstanceId

/** Database-level event storage and locking for PostgreSQL. Events are persisted per instance, and concurrent access is guarded by [[lockWorkflow]]
  * using transaction-level advisory locks.
  */
trait WorkflowStorage[Event] {

  def getEvents(session: Session[IO], id: WorkflowInstanceId): fs2.Stream[IO, Event]
  def saveEvent(session: Session[IO], id: WorkflowInstanceId, event: Event): IO[Unit]

  /** Acquires an exclusive transaction-level advisory lock for the given workflow instance. Must be called within a transaction; the lock is released
    * when the transaction ends. This prevents concurrent processing of events for the same instance.
    */
  def lockWorkflow(session: Session[IO], id: WorkflowInstanceId): IO[Unit]

}

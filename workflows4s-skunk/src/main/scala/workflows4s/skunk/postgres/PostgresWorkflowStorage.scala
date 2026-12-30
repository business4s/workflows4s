package workflows4s.skunk.postgres

import cats.MonadThrow
import cats.syntax.all.*
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*
import workflows4s.runtime.WorkflowInstanceId
import workflows4s.skunk.{ByteCodec, WorkflowStorage}
import workflows4s.utils.StringUtils

// Two using clauses so that the codec can be given explicitly while `MonadThrow[F]` stays implicit
class PostgresWorkflowStorage[F[_], Event](tableName: String = "workflow_journal")(using eventCodec: ByteCodec[Event])(using F: MonadThrow[F])
    extends WorkflowStorage[F, Event] {

  // Rendered by RelationName so that schema-qualified names such as "reporting.workflow_journal" keep working; the
  // `#$relationName` interpolation embeds the result as a literal instead of quoting the whole string as one
  // identifier.
  private val relationName: String = RelationName.render(tableName)

  private val eventCodecSkunk: Codec[Event] =
    bytea.eimap[Event](b => eventCodec.read(b).toEither.leftMap(_.toString))(e => eventCodec.write(e))

  override def getEvents(session: Session[F], id: WorkflowInstanceId): fs2.Stream[F, Event] = {
    val q = sql"select event_data from #$relationName where instance_id = ${text} and template_id = ${text} order by event_id".query(eventCodecSkunk)
    session.stream(q)((id.instanceId, id.templateId), 512)
  }

  override def saveEvent(session: Session[F], id: WorkflowInstanceId, event: Event): F[Unit] = {
    val c = sql"insert into #$relationName (instance_id, template_id, event_data) values (${text}, ${text}, ${bytea})".command
    session.execute(c)((id.instanceId, id.templateId, eventCodec.write(event))).void
  }

  override def lockWorkflow(session: Session[F], id: WorkflowInstanceId): F[Unit] = {
    val q = sql"select pg_try_advisory_xact_lock(${int8})".query(bool)
    session
      .unique(q)(computeLockKey(id))
      .flatMap(acquired => F.raiseUnless(acquired)(new Exception(s"Couldn't acquire lock ${computeLockKey(id)} for $id")))
  }

  /** Postgres locks are identified with a single bigint. We use a SHA-256 hash of the string to generate a unique bigint You may override this method
    * to use a different lock key computation
    */
  protected def computeLockKey(id: WorkflowInstanceId): Long = StringUtils.stringToLong(s"${id.templateId}-${id.instanceId}")
}

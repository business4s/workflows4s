package workflows4s.skunk.postgres

import cats.data.NonEmptyList
import cats.effect.IO
import cats.effect.kernel.Resource
import cats.syntax.all.*
import com.typesafe.scalalogging.StrictLogging
import io.circe.Json
import io.circe.parser.parse
import skunk.*
import skunk.codec.all.*
import skunk.implicits.*
import workflows4s.runtime.WorkflowInstanceId
import workflows4s.runtime.registry.WorkflowRegistry.ExecutionStatus
import workflows4s.runtime.registry.{WorkflowRegistry, WorkflowSearch}
import workflows4s.runtime.wakeup.KnockerUpper
import workflows4s.skunk.OperationSession
import workflows4s.wio.ActiveWorkflow

import java.time.{Clock, Instant, OffsetDateTime, ZoneOffset}
import scala.concurrent.duration.{DurationInt, FiniteDuration}

/** Single postgres-backed table that powers the registry, knocker upper (wakeup poller), and workflow search. One row per workflow instance;
  * `wakeup_at` drives the poller. Use [[initialize]] as a `Resource` to start the poller.
  *
  * The connection source is a `Resource[IO, Session[IO]]`, typically a pool. No session is held by the registry: every operation leases one for its
  * duration and releases it afterwards.
  *
  * When the registry shares its connection source with a Skunk `DatabaseRuntime`, pass that runtime's [[OperationSession]] as `operationSession`:
  * registry writes triggered from inside an instance operation then reuse the session that operation already holds, instead of leasing a second one.
  *
  * Finished rows are deleted by default; pass `keepFinished = true` to retain them. Concurrent upserts are throttled by `updated_at` so a stale write
  * never overwrites a fresher one.
  */
trait PostgresWorkflowRegistry
    extends WorkflowRegistry.Agent[IO]
    with KnockerUpper.Agent[IO]
    with KnockerUpper.Process[IO, Resource[IO, Unit]]
    with WorkflowSearch[IO] {

  /** Workflows last seen `Running` that have not been updated for at least `notUpdatedFor`. Use to recover instances whose execution was interrupted.
    */
  def getExecutingWorkflows(notUpdatedFor: FiniteDuration): fs2.Stream[IO, WorkflowInstanceId]

  /** The connection source this registry leases its sessions from. */
  def sessions: Resource[IO, Session[IO]]

  /** The operation session this registry participates in, if it shares its connection source with a Skunk `DatabaseRuntime`. */
  def operationSession: Option[OperationSession[IO]]
}

object PostgresWorkflowRegistry {

  def apply(
      sessions: Resource[IO, Session[IO]],
      tableName: String = "workflow_registry",
      pollInterval: FiniteDuration = 1.second,
      clock: Clock = Clock.systemUTC(),
      keepFinished: Boolean = false,
      taggers: Map[String, WorkflowRegistry.Tagger[?]] = Map.empty,
      claimTimeout: FiniteDuration = 1.minute,
      operationSession: Option[OperationSession[IO]] = None,
  ): IO[PostgresWorkflowRegistry] =
    IO(new Impl(sessions, tableName, pollInterval, clock, keepFinished, taggers, claimTimeout, operationSession))

  private class Impl(
      val sessions: Resource[IO, Session[IO]],
      tableName: String,
      pollInterval: FiniteDuration,
      clock: Clock,
      keepFinished: Boolean,
      taggers: Map[String, WorkflowRegistry.Tagger[?]],
      claimTimeout: FiniteDuration,
      operationSessionOpt: Option[OperationSession[IO]],
  ) extends PostgresWorkflowRegistry
      with StrictLogging {

    override val operationSession: Option[OperationSession[IO]] = operationSessionOpt

    // Rendered by RelationName so that schema-qualified names such as "reporting.workflow_registry" keep working;
    // the `#$relationName` interpolation embeds the result as a literal instead of quoting the whole string as one
    // identifier.
    private val relationName: String = RelationName.render(tableName)

    private val optTs: Codec[Option[OffsetDateTime]] = timestamptz.opt

    private def nowTs: OffsetDateTime = OffsetDateTime.ofInstant(Instant.now(clock), ZoneOffset.UTC)

    /** Runs `f` on the session of the current operation, if there is one, and on a session leased from the pool otherwise. The session is returned
      * when the operation finishes, fails, or is cancelled.
      *
      * Registry writes are usually triggered from inside a workflow instance operation, which already holds a session. Reusing it keeps the registry
      * write in that operation's transaction and avoids leasing a second session, which would deadlock a pool of size one.
      */
    private def withSession[T](f: Session[IO] => IO[T]): IO[T] =
      operationSessionOpt.fold(sessions.use(f))(_.use(sessions)((session, _) => f(session)))

    override def upsertInstance(inst: ActiveWorkflow[?], executionStatus: ExecutionStatus): IO[Unit] =
      withSession(session => upsertInstanceOn(session, inst, executionStatus))

    private def upsertInstanceOn(session: Session[IO], inst: ActiveWorkflow[?], executionStatus: ExecutionStatus): IO[Unit] = {
      val id       = inst.id
      val now      = nowTs
      val tagsJson = computeTagsJson(inst)

      executionStatus match {
        case ExecutionStatus.Running | ExecutionStatus.Awaiting =>
          val status = executionStatus.toString
          val c      = sql"""INSERT INTO #$relationName (template_id, instance_id, status, created_at, updated_at, tags)
                            |VALUES (${text}, ${text}, ${text}, ${timestamptz}, ${timestamptz}, ${text}::jsonb)
                            |ON CONFLICT (template_id, instance_id)
                            |DO UPDATE SET status = ${text}, updated_at = ${timestamptz}, tags = ${text}::jsonb
                            |WHERE #$relationName.updated_at <= ${timestamptz}""".stripMargin.command
          session.execute(c)(id.templateId, id.instanceId, status, now, now, tagsJson, status, now, tagsJson, now).void
        case ExecutionStatus.Finished if keepFinished           =>
          val status = ExecutionStatus.Finished.toString
          val c      =
            sql"""INSERT INTO #$relationName (template_id, instance_id, status, created_at, updated_at, wakeup_at, tags)
                 |VALUES (${text}, ${text}, ${text}, ${timestamptz}, ${timestamptz}, ${optTs}, ${text}::jsonb)
                 |ON CONFLICT (template_id, instance_id)
                 |DO UPDATE SET status = ${text}, updated_at = ${timestamptz}, wakeup_at = ${optTs}, wakeup_claimed_at = ${optTs}, tags = ${text}::jsonb
                 |WHERE #$relationName.updated_at <= ${timestamptz}""".stripMargin.command
          session
            .execute(c)(
              id.templateId,
              id.instanceId,
              status,
              now,
              now,
              Option.empty[OffsetDateTime],
              tagsJson,
              status,
              now,
              Option.empty[OffsetDateTime],
              Option.empty[OffsetDateTime],
              tagsJson,
              now,
            )
            .void
        case ExecutionStatus.Finished                           =>
          val c = sql"""DELETE FROM #$relationName
                       |WHERE template_id = ${text}
                       |  AND instance_id = ${text}
                       |  AND #$relationName.updated_at <= ${timestamptz}""".stripMargin.command
          session.execute(c)((id.templateId, id.instanceId, now)).void
      }
    }

    override def updateWakeup(id: WorkflowInstanceId, at: Option[Instant]): IO[Unit] =
      withSession(session => updateWakeupOn(session, id, at))

    private def updateWakeupOn(session: Session[IO], id: WorkflowInstanceId, at: Option[Instant]): IO[Unit] = {
      val now = nowTs
      at match {
        case Some(t) =>
          // Upsert so a wakeup can be scheduled before the engine has registered the instance.
          // Resetting the claim marks the new wakeup as not-yet-dispatched, even if set mid-dispatch.
          val wakeupTs = OffsetDateTime.ofInstant(t, ZoneOffset.UTC)
          val c        = sql"""INSERT INTO #$relationName (template_id, instance_id, status, created_at, updated_at, wakeup_at)
                              |VALUES (${text}, ${text}, ${text}, ${timestamptz}, ${timestamptz}, ${timestamptz})
                              |ON CONFLICT (template_id, instance_id)
                              |DO UPDATE SET wakeup_at = ${timestamptz}, wakeup_claimed_at = ${optTs}""".stripMargin.command
          session.execute(c)(id.templateId, id.instanceId, ExecutionStatus.Awaiting.toString, now, now, wakeupTs, wakeupTs, None).void
        case None    =>
          // Plain update — don't resurrect a row deleted because the workflow finished.
          val c = sql"""UPDATE #$relationName SET wakeup_at = ${optTs}, wakeup_claimed_at = ${optTs}
                       |WHERE template_id = ${text} AND instance_id = ${text}""".stripMargin.command
          session.execute(c)(None, None, id.templateId, id.instanceId).void
      }
    }

    override def initialize(wakeUp: WorkflowInstanceId => IO[Unit]): Resource[IO, Unit] =
      pollerStream(wakeUp).compile.drain.background.void

    private def pollerStream(wakeUp: WorkflowInstanceId => IO[Unit]): fs2.Stream[IO, Unit] =
      fs2.Stream
        .awakeEvery[IO](pollInterval)
        .evalMap(_ => dispatchDue(wakeUp).handleErrorWith(e => IO(logger.error("Poller tick failed", e))))

    // Single UPDATE...RETURNING atomically leases all due rows by stamping `wakeup_claimed_at`; concurrent pollers can't double-fire because the
    // WHERE skips rows with a live claim. `wakeup_at` is cleared only after the callback succeeds, so a dispatch that fails or dies mid-flight
    // (shutdown, fiber interrupt, callback error) is retried: on failure the claim is released eagerly, on process death it expires after
    // `claimTimeout` and the row becomes due again. Spurious re-deliveries are safe — waking a workflow with nothing due is a no-op.
    // The claim query runs on its own leased session and is fully materialized before any callback runs: dispatching a wakeup may itself need a
    // session, so holding one across the callbacks would deadlock a small pool.
    private def dispatchDue(wakeUp: WorkflowInstanceId => IO[Unit]): IO[Unit] =
      claimDueRows.flatMap(_.parTraverse_ { case (tpl, inst, dueAt, claimedAt) =>
        val id = WorkflowInstanceId(tpl, inst)
        (IO(logger.debug(s"Dispatching wakeup for $id")) *> wakeUp(id) *> completeDispatch(id, dueAt, claimedAt))
          .handleErrorWith(err => IO(logger.error(s"Wakeup dispatch failed for $id, will retry", err)) *> releaseClaim(id, claimedAt))
      })

    private def claimDueRows: IO[List[(String, String, OffsetDateTime, OffsetDateTime)]] =
      withSession { session =>
        val now            = Instant.now(clock)
        val nowTs          = OffsetDateTime.ofInstant(now, ZoneOffset.UTC)
        val claimExpiredTs = OffsetDateTime.ofInstant(now.minusMillis(claimTimeout.toMillis), ZoneOffset.UTC)
        val q              = sql"""UPDATE #$relationName SET wakeup_claimed_at = ${timestamptz}
                                  |WHERE wakeup_at IS NOT NULL AND wakeup_at <= ${timestamptz}
                                  |  AND (wakeup_claimed_at IS NULL OR wakeup_claimed_at <= ${timestamptz})
                                  |RETURNING template_id, instance_id, wakeup_at, wakeup_claimed_at""".stripMargin
          .query(text *: text *: timestamptz *: timestamptz)
        session.stream(q)((nowTs, nowTs, claimExpiredTs), 512).compile.toList
      }

    // The guards on `wakeup_at` and `wakeup_claimed_at` make this a no-op if the callback (or anyone else) scheduled a new wakeup mid-dispatch.
    private def completeDispatch(id: WorkflowInstanceId, dueAt: OffsetDateTime, claimedAt: OffsetDateTime): IO[Unit] = {
      val c = sql"""UPDATE #$relationName SET wakeup_at = ${optTs}, wakeup_claimed_at = ${optTs}
                   |WHERE template_id = ${text} AND instance_id = ${text}
                   |  AND wakeup_at = ${timestamptz} AND wakeup_claimed_at = ${timestamptz}""".stripMargin.command
      withSession(_.execute(c)(None, None, id.templateId, id.instanceId, dueAt, claimedAt).void)
    }

    private def releaseClaim(id: WorkflowInstanceId, claimedAt: OffsetDateTime): IO[Unit] = {
      val c = sql"""UPDATE #$relationName SET wakeup_claimed_at = ${optTs}
                   |WHERE template_id = ${text} AND instance_id = ${text}
                   |  AND wakeup_claimed_at = ${timestamptz}""".stripMargin.command
      withSession(_.execute(c)(None, id.templateId, id.instanceId, claimedAt).void)
        .handleErrorWith(err => IO(logger.warn(s"Failed to release wakeup claim for $id, it will expire after $claimTimeout", err)))
    }

    override def getExecutingWorkflows(notUpdatedFor: FiniteDuration): fs2.Stream[IO, WorkflowInstanceId] = {
      val q = sql"""SELECT template_id, instance_id
                   |FROM #$relationName
                   |WHERE status = ${text} AND updated_at <= ${timestamptz}
                   |ORDER BY updated_at ASC, template_id ASC, instance_id ASC""".stripMargin
        .query(text *: text)
      fs2.Stream
        .resource(sessions)
        // Read the clock when the stream runs, not when it is created: a stream that is retained and run later
        // would otherwise filter with an obsolete cutoff. Mirrors the Doobie runtime.
        .flatMap { session =>
          fs2.Stream
            .eval(IO.delay(OffsetDateTime.ofInstant(Instant.now(clock).minusMillis(notUpdatedFor.toMillis), ZoneOffset.UTC)))
            .flatMap(cutoffTime => session.stream(q)((ExecutionStatus.Running.toString, cutoffTime), 512))
        }
        .map { case (tpl, inst) => WorkflowInstanceId(tpl, inst) }
    }

    override def search(templateId: String, query: WorkflowSearch.Query): IO[List[WorkflowSearch.Result]] =
      withSession(session => searchOn(session, templateId, query))

    private def searchOn(session: Session[IO], templateId: String, query: WorkflowSearch.Query): IO[List[WorkflowSearch.Result]] = {
      val whereFr  = buildWhere(templateId, query)
      val orderFr  = query.sort match {
        case Some(WorkflowSearch.SortBy.CreatedAsc)  => sql"ORDER BY created_at ASC"
        case Some(WorkflowSearch.SortBy.CreatedDesc) => sql"ORDER BY created_at DESC"
        case Some(WorkflowSearch.SortBy.UpdatedAsc)  => sql"ORDER BY updated_at ASC"
        case Some(WorkflowSearch.SortBy.UpdatedDesc) => sql"ORDER BY updated_at DESC"
        case Some(WorkflowSearch.SortBy.WakeupAsc)   => sql"ORDER BY wakeup_at ASC NULLS LAST"
        case Some(WorkflowSearch.SortBy.WakeupDesc)  => sql"ORDER BY wakeup_at DESC NULLS LAST"
        case None                                    => sql""
      }
      val limitFr  = query.limit.fold[Fragment[Void]](sql"")(l => rawFragment(s"LIMIT $l"))
      val offsetFr = query.offset.fold[Fragment[Void]](sql"")(o => rawFragment(s"OFFSET $o"))

      val q = combineAll(
        sql"SELECT template_id, instance_id, status, created_at, updated_at, wakeup_at, tags::text FROM #$relationName",
        sql" ",
        whereFr,
        sql" ",
        orderFr,
        sql" ",
        limitFr,
        sql" ",
        offsetFr,
      ).query(rowCodec)
      session.stream(q)(skunk.Void, 512).compile.toList.map(_.map(_.toResult))
    }

    override def count(templateId: String, query: WorkflowSearch.Query): IO[Int] =
      withSession(session => countOn(session, templateId, query))

    private def countOn(session: Session[IO], templateId: String, query: WorkflowSearch.Query): IO[Int] = {
      val whereFr = buildWhere(templateId, query)
      val q       = combineAll(sql"SELECT COUNT(*) FROM #$relationName", sql" ", whereFr).query(int8)
      session.unique(q).map(_.toInt)
    }

    private def combineAll(fragments: Fragment[Void]*): Fragment[Void] =
      Fragment(fragments.toList.flatMap(_.parts), sql"".encoder, sql"".origin)

    private def rawFragment(sqlText: String): Fragment[Void] =
      Fragment(List(Left(sqlText)), sql"".encoder, sql"".origin)

    private def intercalateFragments(sep: Fragment[Void], items: List[Fragment[Void]]): Fragment[Void] =
      items match {
        case Nil          => sql""
        case head :: tail => combineAll((head :: tail.flatMap(f => List(combineAll(sep, f))))*)
      }

    private def lit(s: String): Fragment[Void] =
      rawFragment("'" + s.replace("'", "''") + "'")

    private def litTs(t: OffsetDateTime): Fragment[Void] =
      rawFragment("'" + t.toString + "'::timestamptz")

    private def litJson(s: String): Fragment[Void] =
      rawFragment("'" + s.replace("'", "''") + "'::jsonb")

    private def buildWhere(templateId: String, query: WorkflowSearch.Query): Fragment[Void] = {
      val frags = List.newBuilder[Fragment[Void]]
      frags += combineAll(sql"template_id = ", lit(templateId))
      NonEmptyList.fromList(query.status.toList).foreach { nel =>
        frags += combineAll(sql"status IN (", intercalateFragments(combineAll(sql", "), nel.toList.map(v => lit(v.toString))), sql")")
      }
      query.createdAfter.foreach(t => frags += combineAll(sql"created_at > ", litTs(OffsetDateTime.ofInstant(t, ZoneOffset.UTC))))
      query.createdBefore.foreach(t => frags += combineAll(sql"created_at < ", litTs(OffsetDateTime.ofInstant(t, ZoneOffset.UTC))))
      query.updatedAfter.foreach(t => frags += combineAll(sql"updated_at > ", litTs(OffsetDateTime.ofInstant(t, ZoneOffset.UTC))))
      query.updatedBefore.foreach(t => frags += combineAll(sql"updated_at < ", litTs(OffsetDateTime.ofInstant(t, ZoneOffset.UTC))))
      query.wakeupAfter.foreach(t => frags += combineAll(sql"wakeup_at > ", litTs(OffsetDateTime.ofInstant(t, ZoneOffset.UTC))))
      query.wakeupBefore.foreach(t => frags += combineAll(sql"wakeup_at < ", litTs(OffsetDateTime.ofInstant(t, ZoneOffset.UTC))))
      query.tagFilters.foreach {
        case WorkflowSearch.TagFilter.HasKey(k)       => frags += combineAll(sql"jsonb_exists(tags, ", lit(k), sql")")
        case WorkflowSearch.TagFilter.Equals(k, v)    => frags += combineAll(sql"tags @> ", litJson(singleEntryJson(k, v)))
        case WorkflowSearch.TagFilter.In(k, vs)       =>
          NonEmptyList.fromList(vs.toList.map(v => combineAll(sql"tags @> ", litJson(singleEntryJson(k, v))))) match {
            case Some(nel) => frags += combineAll(sql"(", intercalateFragments(combineAll(sql" OR "), nel.toList), sql")")
            case None      => frags += sql"FALSE"
          }
        case WorkflowSearch.TagFilter.NotEquals(k, v) =>
          frags += combineAll(sql"jsonb_exists(tags, ", lit(k), sql") AND NOT (tags @> ", litJson(singleEntryJson(k, v)), sql")")
      }
      combineAll(sql"WHERE ", intercalateFragments(combineAll(sql" AND "), frags.result()))
    }

    // Default `'{}'` skips Json serialization on the hot path when the template has no tagger configured.
    private def computeTagsJson(inst: ActiveWorkflow[?]): String =
      taggers.get(inst.id.templateId) match {
        case Some(tagger) =>
          val tags = tagger.getTags(inst.id, inst.liveState.asInstanceOf)
          if tags.isEmpty then "{}"
          else Json.fromFields(tags.view.mapValues(Json.fromString).toMap).noSpaces
        case None         => "{}"
      }

    private def singleEntryJson(key: String, value: String): String =
      Json.obj(key -> Json.fromString(value)).noSpaces

    private inline def decRow(
        tpl: String,
        inst: String,
        status: String,
        created: OffsetDateTime,
        updated: OffsetDateTime,
        wakeup: Option[OffsetDateTime],
        tagsJson: String,
    ) =
      scala.util.Try(Row(tpl, inst, ExecutionStatus.valueOf(status), created, updated, wakeup, tagsJson)).toEither.leftMap(_.toString)

    private inline def encRow(row: Row): (String, String, String, OffsetDateTime, OffsetDateTime, Option[OffsetDateTime], String) =
      (row.templateId, row.instanceId, row.status.toString, row.createdAt, row.updatedAt, row.wakeupAt, row.tagsJson)

    private given rowCodec: Codec[Row] =
      (text *: text *: text *: timestamptz *: timestamptz *: timestamptz.opt *: text).eimap(decRow)(encRow)
  }

  private case class Row(
      templateId: String,
      instanceId: String,
      status: ExecutionStatus,
      createdAt: OffsetDateTime,
      updatedAt: OffsetDateTime,
      wakeupAt: Option[OffsetDateTime],
      tagsJson: String,
  ) {
    def toResult: WorkflowSearch.Result = {
      val tagsMap = parse(tagsJson).toOption
        .flatMap(_.asObject)
        .map(_.toMap.collect { case (k, v) if v.isString => k -> v.asString.get })
        .getOrElse(Map.empty)
      WorkflowSearch.Result(
        WorkflowInstanceId(templateId, instanceId),
        status,
        createdAt.toInstant,
        updatedAt.toInstant,
        tagsMap,
        wakeupAt.map(_.toInstant),
      )
    }
  }
}

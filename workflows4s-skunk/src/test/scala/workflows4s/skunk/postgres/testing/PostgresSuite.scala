package workflows4s.skunk.postgres.testing

import cats.effect.IO
import cats.effect.kernel.Resource
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.trace.TracerProvider
import com.dimafeng.testcontainers.PostgreSQLContainer
import com.dimafeng.testcontainers.scalatest.TestContainerForAll
import org.scalatest.BeforeAndAfterAll
import org.scalatest.Suite
import skunk.*
import skunk.Session
import skunk.implicits.*

trait PostgresSuite extends TestContainerForAll with BeforeAndAfterAll { self: Suite =>

  override val containerDef: PostgreSQLContainer.Def = PostgreSQLContainer.Def()

  // Built in afterContainersStart (host/port are only known then). The session is allocated once
  // from this resource and shared by all tests; Resource.single would allocate a new connection per
  // `use`, so we keep the allocated pair and release it in afterAll.
  private var sessionResourceOpt: Option[Resource[IO, Session[IO]]] = None
  private var allocatedOpt: Option[(Session[IO], IO[Unit])]         = None

  private def sessionResourceOrAbort: Resource[IO, Session[IO]] =
    sessionResourceOpt.getOrElse(sys.error("PostgresSuite: session resource not initialized; container failed to start?"))

  private def allocatedOrAbort: (Session[IO], IO[Unit]) =
    allocatedOpt.getOrElse(sys.error("PostgresSuite: session not allocated; container failed to start?"))

  /** Exposes the suite's shared session as a Resource. Note: `use` does not allocate a new connection —
    * it borrows the session allocated once for the whole suite.
    */
  protected def sessionResource: Resource[IO, Session[IO]] =
    Resource.make(IO.pure(allocatedOrAbort._1))(_ => allocatedOrAbort._2)

  override def afterContainersStart(container: Containers): Unit = {
    super.afterContainersStart(container)
    val pg = container.asInstanceOf[PostgreSQLContainer]
    given org.typelevel.otel4s.trace.TracerProvider[IO] = TracerProvider.noop[IO]
    given org.typelevel.otel4s.metrics.MeterProvider[IO] = MeterProvider.noop[IO]

    sessionResourceOpt = Some(
      Session
        .Builder[IO]
        .withHost(pg.host)
        .withPort(pg.mappedPort(pg.exposedPorts.head))
        .withDatabase(pg.username)
        .withUserAndPassword(pg.username, pg.password)
        .withSSL(skunk.SSL.None)
        .withTypingStrategy(TypingStrategy.SearchPath)
        .single
    )
    allocatedOpt = Some(sessionResourceOrAbort.allocated.unsafeRunSync())
    createSchema.unsafeRunSync()
  }

  override def afterAll(): Unit = {
    try allocatedOpt.foreach(_._2.unsafeRunSync())
    finally {
      sessionResourceOpt = None
      allocatedOpt = None
      super.afterAll()
    }
  }

  /** Runs the given function with the suite's shared session. The session is allocated once and released when the suite ends. */
  def withSession[A](fa: Session[IO] => A): A =
    fa(allocatedOrAbort._1)

  def createSchema: IO[Unit] = {
    val schemaSql         = scala.io.Source.fromResource("schema/postgres-schema.sql").mkString
    val registrySchemaSql = scala.io.Source.fromResource("schema/postgres-workflow-registry-schema.sql").mkString
    val statements        = (schemaSql + registrySchemaSql)
      .split(";")
      .map(_.trim)
      .filter(s => s.nonEmpty && !s.isBlank)
      .map(_.linesIterator.filter(l => !l.trim.startsWith("--")).mkString("\n").trim)
      .filter(_.nonEmpty)
    val (session, _) = allocatedOrAbort
    statements.toList.traverse_(stmt => session.execute(Fragment(List(Left(stmt)), sql"".encoder, sql"".origin).command).void)
  }

}

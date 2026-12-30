package workflows4s.skunk.postgres.testing

import cats.effect.IO
import cats.effect.kernel.Resource
import cats.effect.unsafe.implicits.global
import cats.syntax.all.*
import com.dimafeng.testcontainers.PostgreSQLContainer
import com.dimafeng.testcontainers.scalatest.TestContainerForAll
import org.scalatest.BeforeAndAfterAll
import org.scalatest.Suite
import skunk.*
import skunk.Session
import skunk.implicits.*
import workflows4s.skunk.OperationSession

trait PostgresSuite extends TestContainerForAll with BeforeAndAfterAll { self: Suite =>

  override val containerDef: PostgreSQLContainer.Def = PostgreSQLContainer.Def()

  private var containerOpt: Option[PostgreSQLContainer] = None

  /** Session resource for the suite's container. Every `use` leases a connection and gives it back afterwards, so tests never hold a connection they
    * do not need.
    */
  protected def sessionResource: Resource[IO, Session[IO]] =
    builder.single

  /** Session resource backed by a pool of `max` connections. Returns the outer pool resource — allocate it once around the test, then pass its inner
    * session resource to `DatabaseRuntime`. Do NOT flatten: that would create a new pool for each `use`.
    */
  protected def pooledSessionResource(max: Int): Resource[IO, Resource[IO, Session[IO]]] =
    builder.pooled(max)

  /** The operation session a runtime under test hands out its sessions through. One per suite is enough: it only ever carries the lease of the
    * operation that is currently running, so several runtimes and tests can share it.
    */
  protected lazy val operationSession: OperationSession[IO] = OperationSession().unsafeRunSync()

  /** Host, port and credentials of the running container. */
  protected def containerCoordinates: (String, Int, String, String) = {
    val pg = containerOrAbort
    (pg.host, pg.mappedPort(pg.exposedPorts.head), pg.username, pg.password)
  }

  /** `Session.Builder` pointing at the running container. */
  protected def builder: Session.Builder[IO] = {
    given org.typelevel.otel4s.trace.TracerProvider[IO]  = org.typelevel.otel4s.trace.TracerProvider.noop[IO]
    given org.typelevel.otel4s.metrics.MeterProvider[IO] = org.typelevel.otel4s.metrics.MeterProvider.noop[IO]
    builderFor[IO]
  }

  /** A `Session.Builder` for any effect, pointing at the running container. */
  protected def builderFor[F[_]](using
      temporal: cats.effect.kernel.Temporal[F],
      tracer: org.typelevel.otel4s.trace.TracerProvider[F],
      meters: org.typelevel.otel4s.metrics.MeterProvider[F],
      network: fs2.io.net.Network[F],
      console: cats.effect.std.Console[F],
  ): Session.Builder[F] = {
    val (host, port, user, password) = containerCoordinates
    Session
      .Builder[F]
      .withHost(host)
      .withPort(port)
      .withDatabase(user)
      .withUserAndPassword(user, password)
      .withSSL(skunk.SSL.None)
      .withTypingStrategy(TypingStrategy.SearchPath)
  }

  private def containerOrAbort: PostgreSQLContainer =
    containerOpt.getOrElse(sys.error("PostgresSuite: container not initialized; container failed to start?"))

  override def afterContainersStart(container: Containers): Unit = {
    super.afterContainersStart(container)
    containerOpt = Some(container.asInstanceOf[PostgreSQLContainer])
    createSchema.unsafeRunSync()
  }

  override def afterAll(): Unit = {
    containerOpt = None
    super.afterAll()
  }

  /** Runs the given function with a session leased from [[sessionResource]]. */
  def withSession[A](f: Session[IO] => IO[A]): IO[A] =
    sessionResource.use(f)

  def createSchema: IO[Unit] = {
    val schemaSql         = scala.io.Source.fromResource("schema/postgres-schema.sql").mkString
    val registrySchemaSql = scala.io.Source.fromResource("schema/postgres-workflow-registry-schema.sql").mkString
    val statements        = (schemaSql + registrySchemaSql)
      .split(";")
      .map(_.trim)
      .filter(s => s.nonEmpty && !s.isBlank)
      .map(_.linesIterator.filter(l => !l.trim.startsWith("--")).mkString("\n").trim)
      .filter(_.nonEmpty)
    withSession { session =>
      statements.toList.traverse_(stmt => session.execute(Fragment(List(Left(stmt)), sql"".encoder, sql"".origin).command).void)
    }
  }

}

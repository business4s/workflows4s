package workflows4s.skunk.postgres.testing

import cats.Show
import cats.effect.std.Console
import fs2.io.net.Network
import workflows4s.skunk.{FiberLocal, Lease, OperationSession}
import zio.interop.catz.*
import zio.{FiberRef, Task, Unsafe, ZIO}

/** Type class instances that let a Skunk `Session` — and with it the whole runtime — run in `ZIO Task` instead of `IO`.
  *
  * They exist to exercise the runtime's effect polymorphism end to end. `zio-interop-cats` supplies `Task`'s cats-effect instances; what is still
  * missing is `Console`, which Skunk uses for TLS output, and `Network`, whose instance Skunk's builder takes as a parameter and that fs2-io only
  * provides for `IO`.
  */
object ZioTaskSupport {

  given taskConsole: Console[Task] with {
    override def readLineWithCharset(charset: java.nio.charset.Charset): Task[String]     =
      ZIO.suspend(ZIO.succeed(scala.io.StdIn.readLine()))
    override def print[A](a: A)(implicit S: Show[A] = Show.fromToString[A]): Task[Unit]   =
      ZIO.suspend(ZIO.succeed(scala.Predef.print(S.show(a))))
    override def println[A](a: A)(implicit S: Show[A] = Show.fromToString[A]): Task[Unit] =
      ZIO.suspend(ZIO.succeed(scala.Predef.println(S.show(a))))
    override def error[A](a: A)(implicit S: Show[A] = Show.fromToString[A]): Task[Unit]   =
      ZIO.suspend(ZIO.succeed(scala.Predef.print("(error) " + S.show(a))))
    override def errorln[A](a: A)(implicit S: Show[A] = Show.fromToString[A]): Task[Unit] =
      ZIO.suspend(ZIO.succeed(scala.Predef.println("(error) " + S.show(a))))
  }

  given taskNetwork: Network[Task] = Network.forAsync[Task]

  /** The session handover for `ZIO Task`: one slot for the whole suite, because participants that share a connection source have to share the slot.
    */
  lazy val operationSession: OperationSession[Task] =
    Unsafe.unsafe { implicit unsafe => OperationSession.fiberLocal[Task](fiberLocal(Option.empty[Lease[Task]])) }

  /** A [[FiberLocal]] for `ZIO Task`, backed by a [[FiberRef]].
    *
    * A `FiberRef` behaves like cats-effect's `IOLocal`: a fiber reads the value its own fiber set, and a fiber forked while a value is set inherits
    * it — which is what lets work forked inside a workflow operation join that operation's session and transaction.
    *
    * `FiberRef.unsafe.make` allocates outside any effect and, unlike `FiberRef.make`, is not tied to a scope that would close it — the slot has to
    * outlive every operation that uses it.
    */
  private def fiberLocal[A](initial: A)(using unsafe: Unsafe): FiberLocal[Task, A] = {
    val slot: FiberRef.WithPatch[A, A => A] = FiberRef.unsafe.make(initial)
    new FiberLocal[Task, A] {
      override def get: Task[A]          = slot.get
      override def set(a: A): Task[Unit] = slot.set(a)
    }
  }

}

package workflows4s.example.docs.skunk

import cats.effect.IO
import cats.effect.kernel.Resource
import skunk.Session
import workflows4s.runtime.WorkflowInstance
import workflows4s.runtime.instanceengine.WorkflowInstanceEngine
import workflows4s.skunk.postgres.PostgresWorkflowStorage
import workflows4s.skunk.{ByteCodec, DatabaseRuntime, OperationSession, WorkflowStorage}
import workflows4s.wio.{WCState, WorkflowContext}

import scala.annotation.nowarn

@nowarn("msg=unused local definition")
object SkunkExample {

  object MyWorkflowCtx extends WorkflowContext {
    type Effect = cats.effect.IO
    sealed trait State
    case class InitialState() extends State
    sealed trait Event
  }

  import MyWorkflowCtx.*
  {
    // doc_start
    val workflow: WIO.Initial                   = ???
    val initialState: State                     = ???
    val sessions: Resource[IO, Session[IO]]     = ??? // typically a pool; lease per operation, never hold one in a handle
    val storage: WorkflowStorage[IO, Event]     = ???
    val engine: WorkflowInstanceEngine[IO, Ctx] = ???
    val templateId                              = "my-workflow"
    // Share it with every other participant of `sessions`, e.g. with the registry the engine was built with
    val operationSession: OperationSession[IO]  = ???

    val runtime: DatabaseRuntime[IO, Ctx]                  =
      DatabaseRuntime.create(workflow, initialState, sessions, engine, storage, templateId, operationSession)
    val wfInstance: IO[WorkflowInstance[IO, WCState[Ctx]]] = runtime.createInstance("1")
    // doc_end
  }

  {
    // doc_postgres_start
    given eventCodec: ByteCodec[Event] = ???

    val storage: WorkflowStorage[IO, Event] = new PostgresWorkflowStorage[IO, Event]()
    // doc_postgres_end
  }

}

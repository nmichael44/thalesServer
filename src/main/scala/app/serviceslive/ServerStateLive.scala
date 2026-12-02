package app.serviceslive

import cats.effect.Async
import cats.effect.std.Queue
import cats.syntax.functor.*

import app.Config.AppConfigUtils.BackendServerConfig
import app.WorkerJob
import app.services.ServerState

private final class ServerStateLive[F[_]](
    val jobQueue: Queue[F, WorkerJob[F]],
) extends ServerState[F]

object ServerStateLive:
  def create[F[_]: Async](backendServer: BackendServerConfig): F[ServerState[F]] =
    Queue
      .bounded[F, WorkerJob[F]](backendServer.getBoundedQueueCapacity)
      .map(ServerStateLive[F](_))
  end create
end ServerStateLive

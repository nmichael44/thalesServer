package app.services

import cats.effect.std.Queue

import app.WorkerJob

trait ServerState[F[_]]:
  val jobQueue: Queue[F, WorkerJob[F]]
end ServerState

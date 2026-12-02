package app.serviceslive

import cats.effect.{Async, Resource}

import java.time.Instant

import app.{AppDependencies, EmailOutboxWorker}
import app.model.AppModel.EmailMessage
import app.services.{EmailService, RepositoryService}
import doobie.ConnectionIO
import org.typelevel.log4cats.Logger

private final class EmailServiceLive(
    repoService: RepositoryService,
) extends EmailService:
  override def queueEmail(msg: EmailMessage, now: Instant): ConnectionIO[Long] =
    repoService.insertEmailIntoOutbox(msg.from, msg.tos, msg.ccs, msg.bccs, msg.subject, msg.body, now)
  end queueEmail
end EmailServiceLive

object EmailServiceLive:
  def create(repoService: RepositoryService): EmailService =
    EmailServiceLive(repoService)
  end create

  def createEmailOutboxWorker[F[_]: { Async, Logger }](
      deps: AppDependencies[F],
      cfg: app.Config.AppConfigUtils.EmailOutboxWorkerConfig,
  ): Resource[F, Unit] =
    EmailOutboxWorker.create(deps.repositoryService, deps.xa, cfg.getPollingInterval, cfg.getFailedEmailRetryDelay)
  end createEmailOutboxWorker
end EmailServiceLive

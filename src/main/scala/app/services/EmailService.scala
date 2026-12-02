package app.services

import java.time.Instant

import app.model.AppModel.EmailMessage
import doobie.ConnectionIO

trait EmailService[F[_]]:
  def queueEmail(msg: EmailMessage, now: Instant): ConnectionIO[Long]

  def sendEmail(msg: EmailMessage): F[Long]
end EmailService

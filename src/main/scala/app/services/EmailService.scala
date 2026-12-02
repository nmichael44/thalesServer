package app.services

import java.time.Instant

import app.model.AppModel.EmailMessage
import doobie.ConnectionIO

trait EmailService:
  def queueEmail(msg: EmailMessage, now: Instant): ConnectionIO[Long]
end EmailService

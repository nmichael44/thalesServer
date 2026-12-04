package app.model

import cats.kernel.Hash

import scala.collection.immutable.BitSet

import app.entrypoints.smithy.UserId

object AppModel:
  opaque type JwtToken = String

  object JwtToken:
    inline def apply(s: String): JwtToken =
      s
    end apply

    extension (token: JwtToken)
      inline def value: String =
        token
      end value
    end extension

    given Ordering[JwtToken] = Ordering.String
    given Hash[JwtToken] = Hash[String]
    given CanEqual[JwtToken, JwtToken] = CanEqual.derived
  end JwtToken

  final case class AuthenticatedUser(
      userId: UserId,
      permissions: BitSet,
      issuedAt: Long,
      origIat: Long,
      expiresAt: Long,
  )

  final case class EmailMessage(
      from: String,
      tos: Seq[String],
      ccs: Seq[String],
      bccs: Seq[String],
      subject: String,
      body: String,
  )

  enum RecipientType derives CanEqual:
    case To
    case Cc
    case Bcc
  end RecipientType

  enum OutboxStatus derives CanEqual:
    case Pending
    case Processing
    case Sent
    case Failed
  end OutboxStatus

  final class EmailOutboxEntry(
      val emailId: Long,
      val fromAddress: String,
      val toAddresses: Seq[String],
      val ccAddresses: Seq[String],
      val bccAddresses: Seq[String],
      val subject: String,
      val body: String,
      val status: OutboxStatus,
      val attempts: Int,
      val lastAttemptTime: Option[java.time.Instant],
      val nextAttemptTime: java.time.Instant,
      val creationTime: java.time.Instant,
      val errorMessage: Option[String],
  )
end AppModel

package app.workerTasks

import cats.data.{EitherT, NonEmptyVector}
import cats.effect.MonadCancelThrow
import cats.syntax.all.*

import java.time.Instant

import app.JobSpecs.{InitiateRecoveryOfUserPasswordError, JobKind, JobResult}
import app.ThalesUtils.GenUtils as U
import app.entrypoints.smithy.{HashedResetPasswordToken, LoginName, UserInDb}
import app.model.AppModel.EmailMessage
import app.services.{EmailService, RepositoryService}
import app.uuid.UUIDGenerator
import doobie.{ConnectionIO, Transactor}
import doobie.implicits.*

private final class InitiateRecoveryOfUserPassword[F[_]: MonadCancelThrow] private (
    repoService: RepositoryService,
    xa: Transactor[F],
    uuidGen: UUIDGenerator[F],
    emailService: EmailService,
    wu: WorkerTaskUtils[F],
) extends WorkerTask[F, JobKind.InitiateRecoveryOfUserPasswordRequest]:
  private def buildRecoveryEmail(user: UserInDb, rawToken: String): EmailMessage =
    EmailMessage(
      from = InitiateRecoveryOfUserPassword.FromAddress,
      tos = Seq(user.email),
      ccs = Seq.empty,
      bccs = Seq.empty,
      subject = InitiateRecoveryOfUserPassword.EmailSubject,
      body =
        s"Hello ${user.firstName},\n\nClick the link below to reset your password:\n\nhttps://thales.com/reset-password?token=$rawToken\n\nIf you did not request this, please ignore this email.\n\nThanks!",
    )
  end buildRecoveryEmail

  private def initiateRecoveryOfUserPasswordDbProgram(
      loginName: LoginName,
      rawToken: String,
      hashedToken: HashedResetPasswordToken,
      now: Instant,
  ): EitherT[ConnectionIO, InitiateRecoveryOfUserPasswordError, (UserInDb, Long)] =
    for
      user <-
        EitherT(
          repoService
            .fetchUsersByLoginNames(NonEmptyVector.one(loginName))
            .map(
              _.get(loginName)
                .toRight(InitiateRecoveryOfUserPasswordError.NoSuchUser),
            ),
        )
      _ <- wu.failIfC(!user.enabled, InitiateRecoveryOfUserPasswordError.UserNotEnabled)
      _ <- EitherT.liftF(repoService.deleteResetUserPasswordTokensForUser(user.userId))
      _ <- EitherT.liftF(
        repoService.insertResetUserPasswordToken(
          hashedToken,
          user.userId,
          now.plusSeconds(InitiateRecoveryOfUserPassword.ResetTokenExpirationSeconds),
        ),
      )
      emailId <- EitherT.liftF(emailService.queueEmail(buildRecoveryEmail(user, rawToken), now))
    yield (user, emailId)
  end initiateRecoveryOfUserPasswordDbProgram

  private val genTokens: EitherT[F, Nothing, (String, HashedResetPasswordToken)] =
    EitherT.liftF(
      uuidGen.generateUUIDAsString
        .map(rawToken => (rawToken, HashedResetPasswordToken(U.hashStringUrlEncoded(rawToken)))),
    )
  end genTokens

  private def normalizeLoginName(loginName: LoginName): LoginName =
    LoginName(loginName.value.strip)
  end normalizeLoginName

  private def initiateRecoveryOfUserPassword(j: JobKind.InitiateRecoveryOfUserPasswordRequest): F[JobResult] =
    val loginName = normalizeLoginName(j.loginName)

    val program: EitherT[F, InitiateRecoveryOfUserPasswordError, HashedResetPasswordToken] =
      for
        _ <- wu.failIfF(loginName.value.isEmpty, InitiateRecoveryOfUserPasswordError.NoSuchUser)
        now <- wu.getNow
        (rawToken, hashedToken) <- genTokens
        (user, emailId) <- initiateRecoveryOfUserPasswordDbProgram(loginName, rawToken, hashedToken, now).transact(xa)
        _ <- EitherT.liftF[F, InitiateRecoveryOfUserPasswordError, Unit](
          wu.logi(s"Password recovery email for '${user.email}' queued in outbox (ID: $emailId)."),
        )
      yield hashedToken

    wu.toResult(program, JobResult.InitiateRecoveryOfUserPasswordResult.apply)
  end initiateRecoveryOfUserPassword

  override def work(job: JobKind.InitiateRecoveryOfUserPasswordRequest): F[JobResult] =
    initiateRecoveryOfUserPassword(job)
  end work
end InitiateRecoveryOfUserPassword

object InitiateRecoveryOfUserPassword:
  private val ResetTokenExpirationSeconds: Long = 900L
  private val FromAddress: String = "noreply@thales.com"
  private val EmailSubject: String = "Reset Your Password"

  def create[F[_]: MonadCancelThrow](
      repoService: RepositoryService,
      xa: Transactor[F],
      uuidGen: UUIDGenerator[F],
      emailService: EmailService,
      wu: WorkerTaskUtils[F],
  ): WorkerTask[F, JobKind.InitiateRecoveryOfUserPasswordRequest] =
    InitiateRecoveryOfUserPassword[F](repoService, xa, uuidGen, emailService, wu)
  end create
end InitiateRecoveryOfUserPassword

package app.workerTasks

import cats.data.{EitherT, NonEmptyVector}
import cats.effect.MonadCancelThrow

import java.time.Instant

import app.JobSpecs.{JobKind, JobResult, ResetUserPasswordError}
import app.ThalesUtils.GenUtils as U
import app.entrypoints.smithy.{HashedResetPasswordToken, HashedUserPassword, ResetPasswordToken, UserId}
import app.services.{PasswordHasherService, RepositoryService}
import doobie.{ConnectionIO, Transactor}
import doobie.implicits.*

private final class ResetUserPassword[F[_]: MonadCancelThrow] private (
    repoService: RepositoryService,
    xa: Transactor[F],
    passwordHasherService: PasswordHasherService[F],
    wu: WorkerTaskUtils[F],
) extends WorkerTask[F, JobKind.ResetUserPasswordRequest]:
  private def validateTokenAndUserDbProgram(
      hashedToken: HashedResetPasswordToken,
      now: Instant,
  ): EitherT[ConnectionIO, ResetUserPasswordError, UserId] =
    for
      (userId, expiry) <- EitherT.fromOptionF(
        repoService.getResetUserPasswordTokenExpiry(hashedToken),
        ResetUserPasswordError.InvalidToken,
      )
      _ <- wu.failIfC(expiry.isBefore(now), ResetUserPasswordError.InvalidToken)
      userInDb <- EitherT.fromOptionF(
        repoService.fetchUsersByUserIds(NonEmptyVector.one(userId)).map(_.get(userId)),
        ResetUserPasswordError.InvalidToken,
      )
      _ <- wu.failIfC(!userInDb.enabled, ResetUserPasswordError.UserNotEnabled)
    yield userId
  end validateTokenAndUserDbProgram

  private def resetUserPasswordDbProgram(
      hashedToken: HashedResetPasswordToken,
      hashedPassword: HashedUserPassword,
      now: Instant,
  ): EitherT[ConnectionIO, ResetUserPasswordError, Unit] =
    for
      userId <- validateTokenAndUserDbProgram(hashedToken, now)
      cnt <- EitherT.liftF(repoService.updateUserPasswordInDb(userId, hashedPassword, now))
      _ <- wu.failIfC(
        cnt != 1,
        ResetUserPasswordError.FailedToUpdateUserRow(s"Expected 1 row to be updated, but in fact updated $cnt."),
      )
      _ <- EitherT.liftF(repoService.deleteResetUserPasswordToken(hashedToken))
    yield ()
  end resetUserPasswordDbProgram

  private def normalizeToken(token: ResetPasswordToken): ResetPasswordToken =
    ResetPasswordToken(token.value.strip)
  end normalizeToken

  private def resetUserPassword(j: JobKind.ResetUserPasswordRequest): F[JobResult] =
    val (resetUserPasswordToken, newPassword) = (normalizeToken(j.token), j.newPassword)
    val hashedToken: HashedResetPasswordToken =
      HashedResetPasswordToken(U.hashStringUrlEncoded(resetUserPasswordToken.value))

    val program: EitherT[F, ResetUserPasswordError, Unit] =
      for
        _ <- wu.logCheckingValidityOfNewPassword
        _ <- wu.validatePassword(newPassword, ResetUserPasswordError.NewPasswordIsInvalid.apply)
        _ <- wu.failIfF[ResetUserPasswordError](resetUserPasswordToken.value.isEmpty, ResetUserPasswordError.InvalidToken)
        now <- wu.getNow
        _ <- wu.logFetchingUserFromDb
        _ <- validateTokenAndUserDbProgram(hashedToken, now).transact(xa)
        _ <- wu.logComputingHashAndUpdatingDb
        hashedPassword <- EitherT.liftF(passwordHasherService.hashPassword(newPassword))
        updateTime <- wu.getNow
        _ <- resetUserPasswordDbProgram(hashedToken, hashedPassword, updateTime).transact(xa)
      yield ()

    wu.toResult(program, JobResult.ResetUserPasswordResult.apply)
  end resetUserPassword

  override def work(job: JobKind.ResetUserPasswordRequest): F[JobResult] =
    resetUserPassword(job)
  end work
end ResetUserPassword

object ResetUserPassword:
  def create[F[_]: MonadCancelThrow](
      repoService: RepositoryService,
      xa: Transactor[F],
      passwordHasherService: PasswordHasherService[F],
      wu: WorkerTaskUtils[F],
  ): WorkerTask[F, JobKind.ResetUserPasswordRequest] =
    ResetUserPassword(repoService, xa, passwordHasherService, wu)
  end create
end ResetUserPassword

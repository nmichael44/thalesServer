package app.workerTasks

import cats.Functor
import cats.syntax.all.*

import app.JobSpecs.{JobKind, JobResult, RenewJwtTokenError}
import app.ThalesUtils.GenUtils as U
import app.services.{AuthService, RenewalError}

private final class RenewJwtToken[F[_]: Functor] private (
    authService: AuthService[F],
) extends WorkerTask[F, JobKind.RenewJwtTokenRequest]:
  private val renewErrorToResponse: Map[RenewalError, RenewJwtTokenError] =
    import U.->

    U.toMap(
      RenewalError.NoSuchUser            -> RenewJwtTokenError.NoSuchUser,
      RenewalError.UserIsDisabled        -> RenewJwtTokenError.UserIsDisabled,
      RenewalError.UserMustResetPassword -> RenewJwtTokenError.UserMustResetPassword,
      RenewalError.RenewalTimeHasExpired -> RenewJwtTokenError.RenewalTimeHasExpired,
    )
  end renewErrorToResponse

  private def renewJwtToken(j: JobKind.RenewJwtTokenRequest): F[JobResult] =
    authService
      .renewToken(j.authenticatedUser)
      .map(_.fold(e => Left(renewErrorToResponse(e)), Right.apply))
      .map(JobResult.RenewJwtTokenResult.apply)
  end renewJwtToken

  override def work(job: JobKind.RenewJwtTokenRequest): F[JobResult] =
    renewJwtToken(job)
  end work
end RenewJwtToken

object RenewJwtToken:
  def create[F[_]: Functor](
      authService: AuthService[F],
  ): WorkerTask[F, JobKind.RenewJwtTokenRequest] =
    RenewJwtToken(authService)
  end create
end RenewJwtToken

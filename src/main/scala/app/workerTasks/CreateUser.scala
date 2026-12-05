package app.workerTasks

import cats.data.{EitherT, ValidatedNec}
import cats.effect.MonadCancelThrow
import cats.syntax.all.*

import java.time.Instant
import scala.util.matching.Regex

import app.JobSpecs.{CreateUserError, JobKind, JobResult}
import app.ThalesUtils.ExtensionMethodUtils.*
import app.ThalesUtils.GenUtils as U
import app.entrypoints.smithy.{HashedUserPassword, LoginName, User, UserId}
import app.services.{CreateUserDbError, PasswordHasherService, RepositoryService}
import doobie.{ConnectionIO, Transactor}
import doobie.implicits.*

private final class CreateUser[F[_]: MonadCancelThrow] private (
    repoService: RepositoryService,
    xa: Transactor[F],
    passwordHasherService: PasswordHasherService[F],
    wu: WorkerTaskUtils[F],
) extends WorkerTask[F, JobKind.CreateUserRequest]:
  private val logCreatingUser: EitherT[F, Nothing, Unit] = wu.logT("Creating user.")
  private val logCheckingParamsPasswordValidity: EitherT[F, Nothing, Unit] = wu.logT("Checking params/password validity.")
  private val logParamsValid: EitherT[F, Nothing, Unit] = wu.logT("Parameters look valid/non-empty.")

  private def normalizeUser(user: User): User =
    user.copy(
      loginName = LoginName(user.loginName.value.trim),
      firstName = user.firstName.trim,
      lastName = user.lastName.trim,
      email = user.email.trim,
      phone = user.phone.trim,
    )
  end normalizeUser

  private def validateUserParameters(user: User): EitherT[F, CreateUserError, Unit] =
    def verifyNonBlank(s: String, name: String): ValidatedNec[(String, String), Unit] =
      (!s.isBlank).valid((), (name, "cannot be empty or blank."))
    end verifyNonBlank

    def verifyEmail(email: String): ValidatedNec[(String, String), Unit] =
      if email.isBlank then ("Email", "cannot be empty or blank.").invalidNec
      else CreateUser.EmailRegex.matches(email).valid((), ("Email", "is not a valid email address."))
    end verifyEmail

    EitherT.fromEither[F](
      (
        verifyNonBlank(user.loginName.value, "LoginName"),
        verifyNonBlank(user.firstName, "FirstName"),
        verifyNonBlank(user.lastName, "LastName"),
        verifyEmail(user.email),
        verifyNonBlank(user.phone, "Phone"),
        verifyNonBlank(user.password.value, "Password"),
      ).mapN(U.const6(()))
        .leftMap(errChain => CreateUserError.InvalidParameters(errChain.toNonEmptyVector))
        .toEither,
    )
  end validateUserParameters

  private def createUserDbProgram(
      user: User,
      creationTime: Instant,
      hashedPassword: HashedUserPassword,
      creatingUserId: UserId,
  ): EitherT[ConnectionIO, CreateUserError, UserId] =
    EitherT(
      repoService.createUser(
        user.loginName,
        user.firstName,
        user.lastName,
        user.email,
        user.phone,
        creationTime,
        hashedPassword,
        user.mustResetPassword,
        creationTime,
        user.enabled,
        creatingUserId,
      ),
    ).leftMap { case CreateUserDbError.UniquenessConstraintViolated(nm) =>
      CreateUserError.UniquenessConstraintViolated(nm)
    }
  end createUserDbProgram

  private def createUser(j: JobKind.CreateUserRequest): F[JobResult] =
    val (user, creatingUserId) = (normalizeUser(j.user), j.creatingUserId)
    val (loginName, password) = (user.loginName, user.password)

    val res: EitherT[F, CreateUserError, UserId] =
      for
        _ <- logCreatingUser
        _ <- logCheckingParamsPasswordValidity
        _ <- validateUserParameters(user)
        _ <- logParamsValid
        _ <- wu.validatePassword(password, CreateUserError.BadPassword.apply)
        _ <- wu.logT(s"Password is valid. Creating user '${loginName.value}'.")
        hashedPassword <- EitherT.liftF(passwordHasherService.hashPassword(password))
        creationTime <- wu.getNow
        userId <- createUserDbProgram(
          user,
          creationTime,
          hashedPassword,
          creatingUserId,
        ).transact(xa)
      yield userId

    wu.toResult(res, JobResult.CreateUserResult.apply)
  end createUser

  override def work(job: JobKind.CreateUserRequest): F[JobResult] =
    createUser(job)
  end work
end CreateUser

object CreateUser:
  private val EmailRegex: Regex = "^[^\\s@]+@[^\\s@]+\\.[^\\s@]+$".r

  def create[F[_]: MonadCancelThrow](
      repoService: RepositoryService,
      xa: Transactor[F],
      passwordHasherService: PasswordHasherService[F],
      wu: WorkerTaskUtils[F],
  ): WorkerTask[F, JobKind.CreateUserRequest] =
    CreateUser[F](repoService, xa, passwordHasherService, wu)
  end create
end CreateUser

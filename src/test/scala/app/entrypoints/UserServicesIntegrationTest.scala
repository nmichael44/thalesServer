package app.entrypoints

import cats.data.NonEmptyVector
import cats.effect.{IO, Resource}
import cats.effect.testing.scalatest.AsyncIOSpec
import cats.syntax.all.*

import org.scalatest.EitherValues.convertLeftProjectionToValuable
import org.scalatest.Inside.*
import org.scalatest.LoneElement.*
import org.scalatest.OptionValues.*
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers

import app.ThalesServer
import app.entrypoints.TestUtils as TU
import app.entrypoints.smithy.{DuplicateRoleIds, InvalidInputParameters, InvalidOrMissingResetPasswordToken, LoginName, LoginNameList, ResetPasswordToken, RoleId, RoleIdList, RoleIdsNotFound, User, UserForbiddenFromCallingEntryPoint, UserId, UserIdList, UserInDb, UserNotFound, UserPassword, UserServices}
import fs2.Stream
import org.http4s.client.Client
import smithy4s.http4s.SimpleRestJsonBuilder

final class UserServicesIntegrationTest extends AsyncFreeSpec with AsyncIOSpec with Matchers:
  private def userServicesResource(client: Client[IO]): Resource[IO, UserServices[IO]] =
    SimpleRestJsonBuilder(app.entrypoints.smithy.UserServices)
      .client(client)
      .uri(TU.serverUri)
      .resource
  end userServicesResource

  private def fetchUserByName(
      userServices: UserServices[IO],
      loginNames: NonEmptyVector[LoginName],
  ): IO[Map[String, UserInDb]] =
    userServices.fetchUsersByLoginNames(LoginNameList(loginNames)).map(_.users)
  end fetchUserByName

  private def fetchUserById(userServices: UserServices[IO], userIds: NonEmptyVector[UserId]): IO[Map[String, UserInDb]] =
    userServices.fetchUsersByUserIds(UserIdList(userIds)).map(_.users)
  end fetchUserById

  private def fetchAllUsersAssociatedWithRoles(
      userServices: UserServices[IO],
      roleIds: NonEmptyVector[RoleId],
  ): IO[Map[String, Vector[UserInDb]]] =
    userServices.fetchAllUsersAssociatedWithRoles(RoleIdList(roleIds)).map(_.roleIdToUsers)
  end fetchAllUsersAssociatedWithRoles

  private def createUser(userServices: UserServices[IO], user: User): IO[UserId] =
    userServices.createUser(user).map(_.userId)
  end createUser

  private def updateUserRolesById(
      userServices: UserServices[IO],
      userId: UserId,
      roleIds: Vector[RoleId],
  ): IO[Unit] =
    userServices.updateUserRolesById(userId, roleIds)
  end updateUserRolesById

  private def updateUserRolesByIdAttempt(
      userServices: UserServices[IO],
      userId: UserId,
      roleIds: Vector[RoleId],
  ): IO[Either[Throwable, Unit]] =
    userServices.updateUserRolesById(userId, roleIds).attempt
  end updateUserRolesByIdAttempt

  private def fetchUserRoleIds(
      userServices: UserServices[IO],
      userIds: NonEmptyVector[UserId],
  ): IO[Map[String, Vector[RoleId]]] =
    userServices
      .fetchUserRoleIds(UserIdList(userIds))
      .map(_.userIdToRoleIds)
  end fetchUserRoleIds

  private def resetMyPassword(userServices: UserServices[IO], newPassword: UserPassword): IO[Unit] =
    userServices.resetMyPassword(newPassword)
  end resetMyPassword

  private def checkResetUserPasswordToken(
      userServices: UserServices[IO],
      token: ResetPasswordToken,
  ): IO[Either[Throwable, Unit]] =
    userServices.checkResetUserPasswordToken(token).attempt
  end checkResetUserPasswordToken

  "UserServices Integration" - {
    "All entry points" in {
      ThalesServer
        .createLogger[IO]
        .flatMap: logger =>
          val baseClientResource =
            for
              _ <- TU.startServer(logger)
              client <- TU.clientResource
            yield client

          val (userId0, u0) = (UserId(0L), LoginName("neo"))
          val p1 = UserPassword("AReal235711Secret!")
          val (userId1, u1) = (UserId(1L), LoginName("brent"))

          val (role0, role1, role2) = (RoleId(0L), RoleId(1L), RoleId(2L))

          val newUser = User(
            loginName = LoginName("trinity"),
            firstName = "Trinity",
            lastName = "Moss",
            email = "abc@foo.com",
            phone = "555-555-5555",
            password = UserPassword("NewSecret123!"),
            mustResetPassword = true,
            enabled = true,
          )

          val roleVec0 = Vector(role0, role1)
          val roleVec1 = Vector(role1, role2)

          baseClientResource.use: baseClient =>
            for
              authClient <- TU
                .loginAndGetToken(baseClient, u0, p1)
                .map(token => TU.mkAuthedClient(baseClient, token))

              (
                usersByName,
                usersById,
                roleIdToUsers,
                createdUserId,
                createdUserById,
                createdUserToRoleIds,
                createdUserToRoleIdsAfterUpdate,
                resForCheckResetUserPass,
                noSuchUserIdRes,
                noSuchRoleIdsRes,
                duplicateRoleIdsRes,
              ) <-
                userServicesResource(authClient).use: userServices =>
                  for
                    usersByName <- fetchUserByName(userServices, NonEmptyVector.of(u0, u1))
                    usersById <- fetchUserById(userServices, NonEmptyVector.of(userId0, userId1))
                    roleIdToUsers <- fetchAllUsersAssociatedWithRoles(userServices, NonEmptyVector.of(role0, role1))
                    createdUserId <- createUser(userServices, newUser)
                    createdUserById <- fetchUserById(userServices, NonEmptyVector.of(createdUserId))
                    _ <- updateUserRolesById(userServices, createdUserId, roleVec0)
                    createdUserToRoleIds <- fetchUserRoleIds(userServices, NonEmptyVector.of(createdUserId))

                    // Error cases for updateUserRolesById
                    noSuchUserIdRes <- updateUserRolesByIdAttempt(userServices, UserId(9999L), roleVec0)
                    noSuchRoleIdsRes <- updateUserRolesByIdAttempt(userServices, createdUserId, Vector(RoleId(9999L)))
                    duplicateRoleIdsRes <- updateUserRolesByIdAttempt(userServices, createdUserId, Vector(role0, role0))

                    _ <- updateUserRolesById(userServices, createdUserId, roleVec1)
                    createdUserToRoleIdsAfterUpdate <- fetchUserRoleIds(userServices, NonEmptyVector.of(createdUserId))
                    _ <- resetMyPassword(userServices, UserPassword("NewSecret123!"))
                    resForCheckResetUserPass <- checkResetUserPasswordToken(userServices, ResetPasswordToken("invalid-token"))

                    // Some parallel tests
                    tasks = Vector(
                      fetchUserByName(userServices, NonEmptyVector.of(u0)),
                      fetchUserByName(userServices, NonEmptyVector.of(u1)),
                      fetchUserById(userServices, NonEmptyVector.of(UserId(2L))),
                      fetchUserById(userServices, NonEmptyVector.of(UserId(3L))),
                      fetchAllUsersAssociatedWithRoles(userServices, NonEmptyVector.of(RoleId(0L))),
                      fetchAllUsersAssociatedWithRoles(userServices, NonEmptyVector.of(RoleId(1L))),
                    )
                    _ <- Stream
                      .emits(Vector.fill(60)(tasks).flatten) // 60 * 6 = 360 requests to the server
                      .covary[IO]
                      .mapAsync(30)(identity) // executed 30 at a time.  There are some windows limits
                      .compile
                      .drain
                  yield (
                    usersByName,
                    usersById,
                    roleIdToUsers,
                    createdUserId,
                    createdUserById,
                    createdUserToRoleIds,
                    createdUserToRoleIdsAfterUpdate,
                    resForCheckResetUserPass,
                    noSuchUserIdRes,
                    noSuchRoleIdsRes,
                    duplicateRoleIdsRes,
                  )
            yield
              // Fetch users by loginName
              usersByName.get("neo").value.firstName shouldBe "Neophytos"
              usersByName.get("brent").value.firstName shouldBe "Brent"

              // Fetch users by userId
              usersById.get("0").value.firstName shouldBe "Neophytos"
              usersById.get("1").value.firstName shouldBe "Brent"

              // Fetch users by roleId
              roleIdToUsers.get("0").value.loneElement.userId.value shouldBe 0L
              roleIdToUsers.get("1").value.loneElement.userId.value shouldBe 1L

              // Create user
              createdUserId.value shouldBe 4

              val (userId, user) = createdUserById.loneElement
              userId shouldBe "4"

              inside(user) { u =>
                u.loginName.value shouldBe "trinity"
                u.firstName shouldBe "Trinity"
                u.lastName shouldBe "Moss"
                u.email shouldBe "abc@foo.com"
                u.phone shouldBe "555-555-5555"
                u.mustResetPassword shouldBe true
                u.enabled shouldBe true
                u.creatingUserId.value shouldBe userId0.value
              }

              // Verify roles were updated successfully
              val userIdStr = createdUserId.value.toString
              createdUserToRoleIds(userIdStr) should contain theSameElementsAs roleVec0
              createdUserToRoleIdsAfterUpdate(userIdStr) should contain theSameElementsAs roleVec1

              // Assert updateUserRolesById error cases
              noSuchUserIdRes.left.value shouldBe a[UserNotFound]
              noSuchRoleIdsRes.left.value shouldBe a[RoleIdsNotFound]
              duplicateRoleIdsRes.left.value shouldBe a[DuplicateRoleIds]

              resForCheckResetUserPass.left.value shouldBe a[InvalidOrMissingResetPasswordToken]
    }

    "should allow clearing all roles and enforce authorization before validation on updateUserRolesById" in {
      ThalesServer
        .createLogger[IO]
        .flatMap: logger =>
          val baseClientResource = TU.startServer(logger) *> TU.clientResource
          val (adminLogin, brentLogin) = (LoginName("neo"), LoginName("brent"))
          val pass = UserPassword("AReal235711Secret!")
          val brentUserId = UserId(1L)

          baseClientResource.use: baseClient =>
            for
              adminClient <- TU.loginAndGetToken(baseClient, adminLogin, pass).map(TU.mkAuthedClient(baseClient, _))
              brentClient <- TU.loginAndGetToken(baseClient, brentLogin, pass).map(TU.mkAuthedClient(baseClient, _))

              // Unauthorized user passing empty roleIds should receive 403 Forbidden (not 400)
              unauthRes <- userServicesResource(brentClient).use: brentUserServices =>
                updateUserRolesByIdAttempt(brentUserServices, brentUserId, Vector.empty)

              // Authorized admin clearing all roles from brent should succeed
              rolesAfterClear <- userServicesResource(adminClient).use: adminUserServices =>
                for
                  _ <- updateUserRolesById(adminUserServices, brentUserId, Vector.empty)
                  roles <- fetchUserRoleIds(adminUserServices, NonEmptyVector.one(brentUserId))
                yield roles
            yield
              unauthRes.left.value shouldBe a[UserForbiddenFromCallingEntryPoint]
              rolesAfterClear(brentUserId.value.toString) shouldBe empty
    }

    "should reject blank fields and invalid email, and trim whitespace on createUser" in {
      ThalesServer
        .createLogger[IO]
        .flatMap: logger =>
          val baseClientResource = TU.startServer(logger) *> TU.clientResource
          val (adminLogin, adminPass) = (LoginName("neo"), UserPassword("AReal235711Secret!"))

          val blankFieldsUser = User(
            loginName = LoginName("   "),
            firstName = "   ",
            lastName = "   ",
            email = "   ",
            phone = "   ",
            password = UserPassword("   "),
            mustResetPassword = false,
            enabled = true,
          )

          val invalidEmailUser = User(
            loginName = LoginName("switch"),
            firstName = "Switch",
            lastName = "Matrix",
            email = "not-an-email",
            phone = "555-123-4567",
            password = UserPassword("NewSecret123!"),
            mustResetPassword = false,
            enabled = true,
          )

          val paddedUser = User(
            loginName = LoginName("  apoc  "),
            firstName = "  Apoc  ",
            lastName = "  Matrix  ",
            email = "  apoc@zion.org  ",
            phone = "  555-999-0000  ",
            password = UserPassword("NewSecret123!"),
            mustResetPassword = false,
            enabled = true,
          )

          baseClientResource.use: baseClient =>
            for
              adminClient <- TU.loginAndGetToken(baseClient, adminLogin, adminPass).map(TU.mkAuthedClient(baseClient, _))
              (blankRes, invalidEmailRes, fetchedPaddedUser, fetchedPaddedUserByName) <- userServicesResource(adminClient).use: adminUserServices =>
                for
                  blank <- adminUserServices.createUser(blankFieldsUser).attempt
                  badEmail <- adminUserServices.createUser(invalidEmailUser).attempt
                  paddedUserId <- createUser(adminUserServices, paddedUser)
                  fetched <- fetchUserById(adminUserServices, NonEmptyVector.one(paddedUserId))
                  fetchedByName <- fetchUserByName(adminUserServices, NonEmptyVector.one(LoginName("  apoc  ")))
                yield (blank, badEmail, fetched, fetchedByName)
            yield
              blankRes.left.value shouldBe a[InvalidInputParameters]
              invalidEmailRes.left.value shouldBe a[InvalidInputParameters]
              val (_, savedUser) = fetchedPaddedUser.loneElement
              inside(savedUser): u =>
                u.loginName.value shouldBe "apoc"
                u.firstName shouldBe "Apoc"
                u.lastName shouldBe "Matrix"
                u.email shouldBe "apoc@zion.org"
                u.phone shouldBe "555-999-0000"
              fetchedPaddedUserByName.get("apoc").value.userId.value shouldBe savedUser.userId.value
    }
  }
end UserServicesIntegrationTest

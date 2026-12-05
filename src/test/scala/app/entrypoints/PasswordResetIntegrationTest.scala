package app.entrypoints

import cats.effect.{IO, Resource}
import cats.effect.testing.scalatest.AsyncIOSpec
import cats.syntax.all.*

import java.sql.DriverManager
import java.time.Instant

import org.scalatest.EitherValues.convertLeftProjectionToValuable
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers

import app.ThalesServer
import app.ThalesUtils.GenUtils as U
import app.entrypoints.TestUtils as TU
import app.entrypoints.smithy.{InvalidOrMissingResetPasswordToken, InvalidUserNameOrPassword, LoginName, LoginServices, ResetPasswordToken, UserIsDisabled, UserPassword, UserServices}
import org.http4s.client.Client
import smithy4s.http4s.SimpleRestJsonBuilder

final class PasswordResetIntegrationTest extends AsyncFreeSpec with AsyncIOSpec with Matchers:
  private val neoLogin: LoginName = LoginName("neo")
  private val neoEmail: String = "nmichael@gmail.com"
  private val disabledLogin: LoginName = LoginName("DisabledLoginName")
  private val disabledUserId: Long = 2L
  private val disabledUserEmail: String = "disabled@gmail.com"
  private val originalPass: UserPassword = UserPassword("AReal235711Secret!")
  private val authedChangedPass: UserPassword = UserPassword("NewAuthedSecretPass1!")
  private val recoveryResetPass: UserPassword = UserPassword("NewSuperSecurePass1!")

  private def loginNeo(client: Client[IO], pass: UserPassword): IO[String] =
    TU.loginAndGetToken(client, neoLogin, pass)
  end loginNeo

  private def loginNeoAttempt(loginServices: LoginServices[IO], pass: UserPassword) =
    loginServices.login(neoLogin, pass).attempt
  end loginNeoAttempt

  private def initiateRecoveryNeo(loginServices: LoginServices[IO]) =
    loginServices.initiateRecoveryOfUserPassword(neoLogin)
  end initiateRecoveryNeo

  private def userServicesResource(client: Client[IO]): Resource[IO, UserServices[IO]] =
    SimpleRestJsonBuilder(app.entrypoints.smithy.UserServices)
      .client(client)
      .uri(TU.serverUri)
      .resource
  end userServicesResource

  private def countTokensForUser(userId: Long): IO[Int] =
    TU.getDbConnection.flatMap: conn =>
      IO.blocking:
        try
          val stmt = conn.prepareStatement("select count(*) from ResetUserPasswordTokens where userId = ?")
          try
            stmt.setLong(1, userId)
            val rs = stmt.executeQuery()
            rs.next()
            val count = rs.getInt(1)
            conn.commit()
            count
          finally stmt.close()
        catch
          case e: Throwable =>
            conn.rollback()
            throw e
        finally conn.close()
  end countTokensForUser

  private def insertKnownToken(token: String, userId: Long, expiry: Instant = Instant.now().plusSeconds(3600)): IO[Unit] =
    val hashedToken = U.hashStringUrlEncoded(token)
    TU.getDbConnection.flatMap: conn =>
      IO.blocking:
        try
          val stmt = conn.prepareStatement(
            "insert into ResetUserPasswordTokens (hashedToken, userId, expirationTime) values (?, ?, ?)",
          )
          try
            stmt.setString(1, hashedToken)
            stmt.setLong(2, userId)
            stmt.setTimestamp(3, java.sql.Timestamp.from(expiry))
            stmt.executeUpdate()
            conn.commit()
          finally stmt.close()
        catch
          case e: Throwable =>
            conn.rollback()
            throw e
        finally conn.close()
  end insertKnownToken

  private def clearTokensForUser(userId: Long): IO[Int] =
    TU.getDbConnection.flatMap: conn =>
      IO.blocking:
        try
          val stmt = conn.prepareStatement("delete from ResetUserPasswordTokens where userId = ?")
          try
            stmt.setLong(1, userId)
            val count = stmt.executeUpdate()
            conn.commit()
            count
          finally stmt.close()
        catch
          case e: Throwable =>
            conn.rollback()
            throw e
        finally conn.close()
  end clearTokensForUser

  private def countOutboxEmailsForRecipient(emailAddress: String): IO[Int] =
    TU.getDbConnection.flatMap: conn =>
      IO.blocking:
        try
          val stmt = conn.prepareStatement("select count(*) from EmailRecipients where emailAddress = ?")
          try
            stmt.setString(1, emailAddress)
            val rs = stmt.executeQuery()
            rs.next()
            val count = rs.getInt(1)
            conn.commit()
            count
          finally stmt.close()
        catch
          case e: Throwable =>
            conn.rollback()
            throw e
        finally conn.close()
  end countOutboxEmailsForRecipient

  private def getUserPasswordUpdateTime(userId: Long): IO[Instant] =
    TU.getDbConnection.flatMap: conn =>
      IO.blocking:
        try
          val stmt = conn.prepareStatement("select userPasswordUpdateTime from Users where userId = ?")
          try
            stmt.setLong(1, userId)
            val rs = stmt.executeQuery()
            rs.next()
            val updateTime = rs.getTimestamp(1).nn.toInstant.nn
            conn.commit()
            updateTime
          finally stmt.close()
        catch
          case e: Throwable =>
            conn.rollback()
            throw e
        finally conn.close()
  end getUserPasswordUpdateTime

  "Password Reset & Change Flow Integration" - {
    "should handle authenticated password change, password recovery, checking reset tokens, and resetting password successfully" in
      ThalesServer
        .createLogger[IO]
        .flatMap: logger =>
          val baseClientResource = TU.startServer(logger) *> TU.clientResource

          baseClientResource.use: baseClient =>
            TU.loginServicesResource(baseClient)
              .use: loginServices =>
                for
                  // --- 1. Authenticated Password Change (ResetMyPassword) ---
                  initialPasswordUpdateTime <- getUserPasswordUpdateTime(0L)
                  neoToken <- loginNeo(baseClient, originalPass)
                  authedClient = TU.mkAuthedClient(baseClient, neoToken)
                  _ <- userServicesResource(authedClient).use: userServices =>
                    userServices.resetMyPassword(authedChangedPass)
                  passwordUpdateTimeAfterAuthedChange <- getUserPasswordUpdateTime(0L)

                  // Verify old password fails
                  loginOldFailRes <- loginNeoAttempt(loginServices, originalPass)
                  // Verify new password works
                  newAuthedToken <- loginNeo(baseClient, authedChangedPass)

                  // --- 2. Initiate Recovery (InitiateRecoveryOfUserPassword) ---
                  initialTokens <- countTokensForUser(0L)
                  initialEmails <- countOutboxEmailsForRecipient(neoEmail)
                  _ <- initiateRecoveryNeo(loginServices)
                  tokensAfterRecovery <- countTokensForUser(0L)
                  // Initiating recovery a second time (with surrounding whitespace) should replace the prior token rather than accumulate tokens
                  _ <- loginServices.initiateRecoveryOfUserPassword(LoginName("  neo  "))
                  tokensAfterSecondRecovery <- countTokensForUser(0L)
                  emailsAfterRecovery <- countOutboxEmailsForRecipient(neoEmail)

                  // --- 3. Check Reset Token (CheckResetUserPasswordToken) ---
                  knownToken = "known-test-reset-password-token"
                  _ <- insertKnownToken(knownToken, 0L)
                  token = ResetPasswordToken(knownToken)
                  paddedToken = ResetPasswordToken(s"  $knownToken  ")
                  newAuthedClient = TU.mkAuthedClient(baseClient, newAuthedToken)
                  _ <- userServicesResource(newAuthedClient).use: userServices =>
                    for
                      resValid <- userServices.checkResetUserPasswordToken(token).attempt
                      resValidPadded <- userServices.checkResetUserPasswordToken(paddedToken).attempt
                      resInvalid <- userServices.checkResetUserPasswordToken(ResetPasswordToken("invalid-token")).attempt
                      resBlank <- userServices.checkResetUserPasswordToken(ResetPasswordToken("   ")).attempt
                    yield
                      resValid.isRight shouldBe true
                      resValidPadded.isRight shouldBe true
                      resInvalid.isLeft shouldBe true
                      resBlank.isLeft shouldBe true

                  // --- 4. Reset User Password (ResetUserPassword) ---
                  _ <- loginServices.resetUserPassword(paddedToken, recoveryResetPass)
                  passwordUpdateTimeAfterRecoveryReset <- getUserPasswordUpdateTime(0L)

                  // Verify new login behavior
                  loginAuthedFailRes <- loginNeoAttempt(loginServices, authedChangedPass)
                  loginNewSuccessToken <- loginNeo(baseClient, recoveryResetPass)

                  // --- 5. Clean up remaining token trash ---
                  // The auto-generated token from the Initiate Recovery step was never used or deleted
                  // (as we bypassed it by injecting and using our known test token instead).
                  // We manually clean it up here to leave the test database in a pristine state by
                  // deleting remaining active tokens only for this specific test user (neo, UserId 0).
                  // We assert that exactly 1 row (the auto-generated token) was cleaned up.
                  deletedCount <- clearTokensForUser(0L)

                  // --- 6. Revert user password back to original to avoid side-effects for other tests ---
                  finalAuthToken <- loginNeo(baseClient, recoveryResetPass)
                  finalAuthedClient = TU.mkAuthedClient(baseClient, finalAuthToken)
                  _ <- userServicesResource(finalAuthedClient).use: userServices =>
                    userServices.resetMyPassword(originalPass)
                yield
                  loginOldFailRes.left.value shouldBe a[InvalidUserNameOrPassword]
                  newAuthedToken should not be empty
                  passwordUpdateTimeAfterAuthedChange.isAfter(initialPasswordUpdateTime) shouldBe true
                  initialTokens shouldBe 0
                  initialEmails shouldBe 0
                  tokensAfterRecovery shouldBe 1
                  tokensAfterSecondRecovery shouldBe 1
                  emailsAfterRecovery shouldBe 2
                  loginAuthedFailRes.left.value shouldBe a[InvalidUserNameOrPassword]
                  loginNewSuccessToken should not be empty
                  passwordUpdateTimeAfterRecoveryReset.isAfter(passwordUpdateTimeAfterAuthedChange) shouldBe true
                  deletedCount shouldBe 1

    "should not create a reset token or queue an email when a disabled user initiates password recovery" in
      ThalesServer
        .createLogger[IO]
        .flatMap: logger =>
          val baseClientResource = TU.startServer(logger) *> TU.clientResource

          baseClientResource.use: baseClient =>
            TU.loginServicesResource(baseClient)
              .use: loginServices =>
                for
                  initialTokens <- countTokensForUser(disabledUserId)
                  initialEmails <- countOutboxEmailsForRecipient(disabledUserEmail)
                  _ <- loginServices.initiateRecoveryOfUserPassword(disabledLogin)
                  tokensAfterRecovery <- countTokensForUser(disabledUserId)
                  emailsAfterRecovery <- countOutboxEmailsForRecipient(disabledUserEmail)
                yield
                  initialTokens shouldBe 0
                  initialEmails shouldBe 0
                  tokensAfterRecovery shouldBe 0
                  emailsAfterRecovery shouldBe 0

    "should reject resetUserPassword for missing tokens, expired tokens, and disabled users" in
      ThalesServer
        .createLogger[IO]
        .flatMap: logger =>
          val baseClientResource = TU.startServer(logger) *> TU.clientResource

          baseClientResource.use: baseClient =>
            TU.loginServicesResource(baseClient)
              .use: loginServices =>
                val expiredTokenStr = "expired-test-reset-token"
                val disabledUserTokenStr = "disabled-user-test-reset-token"

                for
                  _ <- insertKnownToken(expiredTokenStr, 0L, Instant.now().minusSeconds(60))
                  _ <- insertKnownToken(disabledUserTokenStr, disabledUserId)
                  missingTokenRes <- loginServices.resetUserPassword(ResetPasswordToken("non-existent-token"), recoveryResetPass).attempt
                  expiredTokenRes <- loginServices.resetUserPassword(ResetPasswordToken(expiredTokenStr), recoveryResetPass).attempt
                  disabledUserRes <- loginServices.resetUserPassword(ResetPasswordToken(disabledUserTokenStr), recoveryResetPass).attempt
                  _ <- clearTokensForUser(0L)
                  _ <- clearTokensForUser(disabledUserId)
                yield
                  missingTokenRes.left.value shouldBe a[InvalidOrMissingResetPasswordToken]
                  expiredTokenRes.left.value shouldBe a[InvalidOrMissingResetPasswordToken]
                  disabledUserRes.left.value shouldBe a[UserIsDisabled]
  }
end PasswordResetIntegrationTest

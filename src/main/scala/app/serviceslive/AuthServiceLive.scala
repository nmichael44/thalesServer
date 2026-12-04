package app.serviceslive

import cats.data.{EitherT, NonEmptyVector, OptionT}
import cats.effect.Async
import cats.syntax.all.*

import java.util.Base64
import scala.collection.immutable.BitSet
import scala.util.control.NoStackTrace

import AuthServiceLive.given
import app.Config.AppConfigUtils.AuthConfig
import app.ThalesUtils.ExtensionMethodUtils.*
import app.ThalesUtils.GenUtils as U
import app.ThalesUtils.TimeUtils
import app.entrypoints.smithy.{PermissionInDb, UserId, UserInDb}
import app.mem_caches.MemCache
import app.model.AppModel.{AuthenticatedUser, JwtToken}
import app.services.{AuthService, ClockService, RenewalError, RepositoryService}
import app.uuid.UUIDGenerator
import com.github.plokhotnyuk.jsoniter_scala.core.*
import com.github.plokhotnyuk.jsoniter_scala.macros.*
import doobie.ConnectionIO
import doobie.Transactor
import doobie.implicits.*
import org.typelevel.log4cats.Logger
import pdi.jwt.{Jwt, JwtAlgorithm, JwtClaim, JwtOptions}
import pdi.jwt.algorithms.JwtHmacAlgorithm

private final class AuthServiceLive[F[_]: { Async as async, Logger }] private (
    appName: String,
    authConfig: AuthConfig,
    clockService: ClockService[F],
    repoService: RepositoryService,
    xa: Transactor[F],
    authUserMemCache: MemCache[F, JwtToken, AuthenticatedUser],
    uuidGenerator: UUIDGenerator[F],
) extends AuthService[F]:
  private val tokenExpirationPeriodInSeconds: Long = authConfig.getExpirationPeriodInSeconds
  private val tokenExpirationPeriod: java.time.Duration = java.time.Duration.ofSeconds(tokenExpirationPeriodInSeconds)

  private inline val TokenCacheEnabled = true

  private val jwtEncodingAlgorithm: JwtHmacAlgorithm =
    JwtAlgorithm
      .fromString(authConfig.getJwtEncodingAlgorithm)
      .safeAs[JwtHmacAlgorithm]
      .getOrElse(throw new AssertionError("We only support Hmac algorithms for token encryption.") with NoStackTrace)

  private val jwtDecodingAlgorithmList: Seq[JwtHmacAlgorithm] = Seq(jwtEncodingAlgorithm)

  private def generateTokenAndUser(
      userId: UserId,
      permissions: Vector[PermissionInDb],
      origIatOpt: Option[Long],
      nowEpochSec: Long,
  ): F[(JwtToken, AuthenticatedUser)] =
    uuidGenerator.generateUUIDAsString.flatMap: uuid =>
      async.delay:
        val expiryEpochSec = nowEpochSec + tokenExpirationPeriodInSeconds

        val permBitSet = AuthServiceLive.permissionsToBitSet(permissions)
        val origIat = origIatOpt.getOrElse(nowEpochSec)

        val payload = AuthServiceLive.TokenPayload(
          permissions = permBitSet,
          origIat = origIat,
        )
        val claim = JwtClaim(
          content = writeToString(payload),
          issuer = Some(appName),
          subject = Some(userId.toString),
          issuedAt = Some(nowEpochSec),
          expiration = Some(expiryEpochSec),
          jwtId = Some(uuid),
        )
        val token = JwtToken(Jwt.encode(claim, authConfig.getSecretKey, jwtEncodingAlgorithm))
        val authUser = AuthenticatedUser(userId, permBitSet, nowEpochSec, origIat, expiryEpochSec)

        (token, authUser)
  end generateTokenAndUser

  override def createToken(user: UserInDb, permissions: Vector[PermissionInDb], origIatOpt: Option[Long]): F[JwtToken] =
    val userId = user.userId

    for
      nowEpochSec <- clockService.nowEpochSeconds
      (token, authUser) <- generateTokenAndUser(userId, permissions, origIatOpt, nowEpochSec)
      _ <- async.whenA(TokenCacheEnabled):
        U.logi(s"Caching user ($userId) in MemCache.") *>
          authUserMemCache.put(token, authUser, tokenExpirationPeriod)
    yield token
  end createToken

  private def decodeWithOpts(token: JwtToken, options: JwtOptions): Either[Throwable, JwtClaim] =
    Jwt.decode(token.value, authConfig.getSecretKey, jwtDecodingAlgorithmList, options).toEither
  end decodeWithOpts

  private def decodeJwtToken(token: JwtToken): EitherT[F, Throwable, JwtClaim] =
    EitherT(async.delay(decodeWithOpts(token, JwtOptions.DEFAULT)))
  end decodeJwtToken

  private def jwtClaimToAuthenticatedUser(jwtClaim: JwtClaim): EitherT[F, Throwable, AuthenticatedUser] =
    EitherT:
      async.delay:
        Either.catchNonFatal:
          val p = readFromString[AuthServiceLive.TokenPayload](jwtClaim.content)
          AuthenticatedUser(
            userId = UserId(jwtClaim.subject.get.toLong),
            permissions = p.permissions,
            issuedAt = jwtClaim.issuedAt.get,
            origIat = p.origIat,
            expiresAt = jwtClaim.expiration.get,
          )
  end jwtClaimToAuthenticatedUser

  private val logValidationTokenCacheEnabled: F[Unit] = U.logi("Validation token cache is enabled. Looking for token in MemCache.")
  private val logValidationTokenCacheDisabled: F[Unit] = U.logi("Validation token cache is disabled.")
  private val logValidationTokenNotFound: F[Unit] = U.logi("Validation token was not found in MemCache!")
  private val logValidationTokenFound: AuthenticatedUser => F[Unit] = _ => U.logi("Validation token was found in MemCache!")

  private val tokenNotFoundInCache: F[Option[AuthenticatedUser]] = async.pure(None)
  private val logCacheDisabledAndReturnNoToken: F[Option[AuthenticatedUser]] = logValidationTokenCacheDisabled *> tokenNotFoundInCache

  private def getCachedUserOpt(token: JwtToken): F[Option[AuthenticatedUser]] =
    if TokenCacheEnabled then
      for
        _ <- logValidationTokenCacheEnabled
        tokenOpt <- authUserMemCache.get(token)
        _ <- tokenOpt.fold(logValidationTokenNotFound)(logValidationTokenFound)
      yield tokenOpt
    else logCacheDisabledAndReturnNoToken

  override def validateToken(token: JwtToken): F[Either[Throwable, AuthenticatedUser]] =
    getCachedUserOpt(token).flatMap(_.fold(authenticateAndCacheUser(token))(acceptCachedUser))
  end validateToken

  private def acceptCachedUser(authUser: AuthenticatedUser): F[Either[Throwable, AuthenticatedUser]] =
    U.logi(s"User (${authUser.userId}) found in MemCache.") *> async.pure(Right(authUser))
  end acceptCachedUser

  private def logCachingUserForDuration(duration: java.time.Duration): F[Unit] =
    U.logi(s"Token is valid. Caching user in MemCache for duration (${TimeUtils.durationToString(duration)}).")
  end logCachingUserForDuration

  private def addUserToCache(token: JwtToken, authUser: AuthenticatedUser): F[Unit] =
    clockService.nowEpochSeconds.flatMap: now =>
      val secs = authUser.expiresAt - now
      async.whenA(secs > 0):
        val ttlDuration = java.time.Duration.ofSeconds(secs)
        logCachingUserForDuration(ttlDuration) *>
          authUserMemCache.put(token, authUser, ttlDuration)
  end addUserToCache

  private def authenticateAndCacheUser(token: JwtToken): F[Either[Throwable, AuthenticatedUser]] =
    (for
      jwtClaim <- decodeJwtToken(token)
      authUser <- jwtClaimToAuthenticatedUser(jwtClaim)
      _ <- EitherT.liftF(async.whenA(TokenCacheEnabled)(addUserToCache(token, authUser)))
    yield authUser).value
  end authenticateAndCacheUser

  private def getUserWithPermissions(userId: UserId): F[Option[(UserInDb, Vector[PermissionInDb])]] =
    val userIdVec = NonEmptyVector.one(userId)
    val dbProgram: OptionT[ConnectionIO, (UserInDb, Vector[PermissionInDb])] =
      for
        user <- OptionT(repoService.fetchUsersByUserIds(userIdVec).map(_.get(userId)))
        permissions <- OptionT.liftF(repoService.fetchUserPermissions(userId))
      yield (user, permissions)

    // Note here that an expression like:
    //    dbProgram.value.transact(xa)
    // also works and produces the same result. BUT, this is only
    // because this is a readonly operation.  If it wasn't, then
    // the expression above commits the transaction,
    // but the one below *rolls-back* the transaction.
    // We keep the semantically correct one here.
    dbProgram.transact(xa).value
  end getUserWithPermissions

  private val noSuchUserError: F[Either[RenewalError, JwtToken]] = U.leftF(RenewalError.NoSuchUser)
  private val userIsDisabledError: F[Either[RenewalError, JwtToken]] = U.leftF(RenewalError.UserIsDisabled)
  private val userMustResetPasswordError: F[Either[RenewalError, JwtToken]] = U.leftF(RenewalError.UserMustResetPassword)
  private val renewalTimeHasExpiredError: F[Either[RenewalError, JwtToken]] = U.leftF(RenewalError.RenewalTimeHasExpired)

  override def renewToken(authenticatedUser: AuthenticatedUser): F[Either[RenewalError, JwtToken]] =
    for
      nowEpochSeconds <- clockService.nowEpochSeconds
      response <-
        val origIat = authenticatedUser.origIat
        val sessionLifetimeInSeconds = nowEpochSeconds - origIat
        if sessionLifetimeInSeconds <= authConfig.getAllowedRenewalPeriodInSeconds
        then
          getUserWithPermissions(authenticatedUser.userId).flatMap:
            _.fold(noSuchUserError): (userInDb, permissions) =>
              if !userInDb.enabled then userIsDisabledError
              else if userInDb.mustResetPassword then userMustResetPasswordError
              else createToken(userInDb, permissions, Some(origIat)).map(Right.apply)
        else renewalTimeHasExpiredError
    yield response
  end renewToken
end AuthServiceLive

object AuthServiceLive:
  def create[F[_]: { Async, Logger }](
      appName: String,
      authConfig: AuthConfig,
      clockService: ClockService[F],
      boRepoService: RepositoryService,
      xa: Transactor[F],
      authUserMemCache: MemCache[F, JwtToken, AuthenticatedUser],
      uuidGenerator: UUIDGenerator[F],
  ): AuthService[F] =
    AuthServiceLive[F](appName, authConfig, clockService, boRepoService, xa, authUserMemCache, uuidGenerator)
  end create

  private def permissionsToBitSet(perms: Seq[PermissionInDb]): BitSet =
    perms.view.map(_.permissionId.value.toInt).to(BitSet)
  end permissionsToBitSet

  private val BytesPerLong: Int = java.lang.Long.BYTES
  private val BitsPerByte: Int = java.lang.Byte.SIZE
  private val ByteMask: Long = 0xffL

  private val urlEncoder: Base64.Encoder = Base64.getUrlEncoder.withoutPadding

  private[serviceslive] def bitSetToString(bs: BitSet): String =
    val words = bs.toBitMask
    if words.isEmpty then ""
    else
      val rawBytes = new Array[Byte](words.length * BytesPerLong)
      var idx = 0
      var w = 0
      while w < words.length do
        var word = words(w)
        var b = 0
        while b < BytesPerLong do
          rawBytes(idx) = (word & ByteMask).toByte
          word >>>= BitsPerByte
          idx += 1
          b += 1
        w += 1
      var trimmedLen = rawBytes.length
      while trimmedLen > 0 && rawBytes(trimmedLen - 1) == 0 do trimmedLen -= 1
      val bytes = if trimmedLen == rawBytes.length then rawBytes else rawBytes.take(trimmedLen)
      urlEncoder.encodeToString(bytes)
  end bitSetToString

  private val urlDecoder: Base64.Decoder = Base64.getUrlDecoder

  private[serviceslive] def stringToBitSet(s: String): BitSet =
    val bytes = urlDecoder.decode(s)
    if bytes.isEmpty then BitSet.empty
    else
      val numWords = (bytes.length + BytesPerLong - 1) / BytesPerLong
      val words = new Array[Long](numWords)
      var i = 0
      while i < bytes.length do
        val wordIdx = i / BytesPerLong
        val bitShift = (i % BytesPerLong) * BitsPerByte
        words(wordIdx) |= (bytes(i).toLong & ByteMask) << bitShift
        i += 1
      BitSet.fromBitMaskNoCopy(words)
  end stringToBitSet

  private given bitSetCodec: JsonValueCodec[BitSet] = new JsonValueCodec[BitSet]:
    override def decodeValue(in: JsonReader, default: BitSet): BitSet =
      import scala.language.unsafeNulls
      stringToBitSet(in.readString(null))
    end decodeValue

    override def encodeValue(x: BitSet, out: JsonWriter): Unit =
      out.writeVal(bitSetToString(x))
    end encodeValue

    override def nullValue: BitSet =
      BitSet.empty
    end nullValue
  end bitSetCodec

  private final case class TokenPayload(permissions: BitSet, origIat: Long)

  private given tokenPayloadCodec: JsonValueCodec[TokenPayload] = JsonCodecMaker.make
end AuthServiceLive

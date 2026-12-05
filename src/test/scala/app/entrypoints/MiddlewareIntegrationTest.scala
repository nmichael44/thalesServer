package app.entrypoints

import cats.effect.{Async, IO}
import cats.effect.std.Env
import cats.effect.testing.scalatest.AsyncIOSpec
import cats.syntax.all.*

import org.scalatest.OptionValues.*
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers

import app.ThalesServer
import app.ThalesUtils.RequestHeaderUtils
import app.entrypoints.TestUtils as TU
import fs2.compression.Compression
import fs2.io.net.Network
import org.http4s.{Header, Headers, MediaType, Method, Request, Status}
import org.http4s.headers.`Content-Type`
import org.http4s.implicits.*

final class MiddlewareIntegrationTest extends AsyncFreeSpec with AsyncIOSpec with Matchers:
  private val OversizedBodyBytes: Int = 2 * 1024 * 1024 + 1024
  private val CustomRequestId: String = "custom-trace-id-413"

  private val asyncIO: Async[IO] = IO.asyncForIO
  private val envIO: Env[IO] = IO.envForIO
  private val networkIO: Network[IO] = Network.forAsync[IO](using asyncIO)
  private val compressionIO: Compression[IO] = Compression.forSync[IO](using asyncIO)

  "Middleware Integration" - {
    "should include X-Request-ID header on 413 Payload Too Large responses" in
      ThalesServer
        .createLogger[IO]
        .flatMap: logger =>
          val httpAppResource =
            for
              _ <- TU.setEnvVariables.toResource
              httpApp <- ThalesServer.httpAppResource[IO](using asyncIO, envIO, networkIO, compressionIO, logger)
            yield httpApp

          val oversizedPayload = s"""{"loginName":"neo","password":"${"a" * OversizedBodyBytes}"}"""

          httpAppResource.use: httpApp =>
            val reqWithTraceId = Request[IO](
              method = Method.POST,
              uri = uri"/login",
              headers = Headers(
                `Content-Type`(MediaType.application.json),
                Header.Raw(RequestHeaderUtils.XRequestId, CustomRequestId),
              ),
            ).withEntity(oversizedPayload)

            val reqWithoutTraceId = Request[IO](
              method = Method.POST,
              uri = uri"/login",
              headers = Headers(`Content-Type`(MediaType.application.json)),
            ).withEntity(oversizedPayload)

            for
              resp1 <- httpApp.run(reqWithTraceId)
              resp2 <- httpApp.run(reqWithoutTraceId)
            yield
              resp1.status.code shouldBe Status.PayloadTooLarge.code
              resp1.headers.get(RequestHeaderUtils.XRequestId).value.head.value shouldBe CustomRequestId
              resp2.status.code shouldBe Status.PayloadTooLarge.code
              resp2.headers.get(RequestHeaderUtils.XRequestId).value.head.value should not be empty
  }
end MiddlewareIntegrationTest

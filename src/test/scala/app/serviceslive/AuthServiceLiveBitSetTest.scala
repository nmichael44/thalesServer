package app.serviceslive

import java.util.Base64
import scala.collection.immutable.BitSet

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

final class AuthServiceLiveBitSetTest extends AnyFreeSpec with Matchers:
  private given CanEqual[BitSet, BitSet] = CanEqual.derived

  private val urlEncoder: Base64.Encoder = Base64.getUrlEncoder.withoutPadding

  private def javaBitSetEncoded(bits: Int*): String =
    val jbs = java.util.BitSet()
    bits.foreach(jbs.set)
    urlEncoder.encodeToString(jbs.toByteArray)
  end javaBitSetEncoded

  "AuthServiceLive BitSet Base64 codec" - {
    "should round-trip empty, single-word, boundary, and multi-word BitSets" in {
      val cases = Vector(
        BitSet.empty,
        BitSet(0),
        BitSet(0, 1, 2, 11),
        BitSet(63),
        BitSet(0, 63, 64),
        BitSet(0, 64, 127, 128, 130, 255),
      )

      cases.foreach: bs =>
        val encoded = AuthServiceLive.bitSetToString(bs)
        val decoded = AuthServiceLive.stringToBitSet(encoded)
        decoded shouldBe bs
    }

    "should be wire-compatible with java.util.BitSet encoding" in {
      val bitSets = Vector(
        Seq.empty[Int],
        Seq(0),
        Seq(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11),
        Seq(7, 8, 63, 64, 130),
      )

      bitSets.foreach: bits =>
        val scalaBs = BitSet.fromSpecific(bits)
        val expectedWire = javaBitSetEncoded(bits*)
        AuthServiceLive.bitSetToString(scalaBs) shouldBe expectedWire
        AuthServiceLive.stringToBitSet(expectedWire) shouldBe scalaBs
    }
  }
end AuthServiceLiveBitSetTest

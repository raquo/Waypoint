package com.raquo.waypoint

import com.raquo.waypoint.fixtures.UnitSpec

import scala.scalajs.js
import scala.util.{Failure, Success}

class HistoryCodecSpec extends UnitSpec {

  private val pageError = new Exception("Test codec can't decode this")

  private val codec = new HistoryCodec[String](
    serializePage = page => page,
    deserializePage = pageStr => {
      if (pageStr == "bad") {
        throw pageError
      } else {
        pageStr
      }
    }
  )

  it("decodes our index and page") {
    codec.decodeState("5|hello") shouldBe ((Some(5), Some(Success("hello"))))
  }

  it("decodes a page that contains our separator") {
    codec.decodeState("5|a|b") shouldBe ((Some(5), Some(Success("a|b"))))
    codec.decodeIndex("5|a|b") shouldBe Some(5)
  }

  it("decodes a string that only looks like it has our index prefix as a whole page") {
    codec.decodeState("|x") shouldBe ((None, Some(Success("|x"))))
    codec.decodeState("abc|def") shouldBe ((None, Some(Success("abc|def"))))
  }

  it("decodes an entry where we saved only the index, without an error") {
    codec.decodeState(codec.encodeIndexOnly(5)) shouldBe ((Some(5), None))
  }

  it("keeps the index of an entry whose page fails to decode, and gives the error, with its cause") {
    val (maybeIndex, maybePage) = codec.decodeState("5|bad")
    maybeIndex shouldBe Some(5)
    maybePage match {
      case Some(Failure(err: WaypointException)) =>
        err.getMessage should startWith("[Waypoint] Unable to deserialize history state")
        err.getCause shouldBe pageError
      case other =>
        fail(s"Expected an invalid state error, got: $other")
    }
  }

  it("decodes a string without our index prefix as a whole page, as saved by Waypoint v9") {
    codec.decodeState("hello") shouldBe ((None, Some(Success("hello"))))
  }

  it("gives an error, with its cause, for a string without our index prefix that fails to decode") {
    val (maybeIndex, maybePage) = codec.decodeState("bad")
    maybeIndex shouldBe None
    maybePage match {
      case Some(Failure(err: WaypointException)) =>
        err.getMessage should startWith("[Waypoint] Unable to deserialize history state")
        err.getCause shouldBe pageError
      case other =>
        fail(s"Expected an invalid state error, got: $other")
    }
  }

  it("gives an error for state that is not a string") {
    val (maybeIndex, maybePage) = codec.decodeState(js.Dynamic.literal(foo = 1))
    maybeIndex shouldBe None
    maybePage match {
      case Some(Failure(err: WaypointException)) =>
        err.getMessage should startWith("[Waypoint] Unable to deserialize history state")
      case other =>
        fail(s"Expected an invalid state error, got: $other")
    }
  }

  it("gives neither index nor page for null state") {
    codec.decodeState(null) shouldBe ((None, None))
  }
}

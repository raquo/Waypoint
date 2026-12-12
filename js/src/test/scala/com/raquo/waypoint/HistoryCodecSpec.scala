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

  it("gives an error for state that is not ours") {
    List[Any]("not ours", js.Dynamic.literal(foo = 1)).foreach { state =>
      val (maybeIndex, maybePage) = codec.decodeState(state)
      maybeIndex shouldBe None
      maybePage match {
        case Some(Failure(err: WaypointException)) =>
          err.getMessage should startWith("[Waypoint] Unable to deserialize history state")
        case other =>
          fail(s"Expected an invalid state error for $state, got: $other")
      }
    }
    succeed
  }

  it("gives neither index nor page for null state") {
    codec.decodeState(null) shouldBe ((None, None))
  }
}

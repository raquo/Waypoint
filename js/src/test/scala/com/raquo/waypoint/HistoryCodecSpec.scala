package com.raquo.waypoint

import com.raquo.waypoint.fixtures.UnitSpec

import scala.scalajs.js
import scala.util.{Failure, Success, Try}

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

  /** JSON of a state, to compare states by their contents. */
  private def json(state: js.Any): String = js.JSON.stringify(state)

  private def ourState(index: js.Any, page: js.Any): js.Any = {
    js.Dynamic.literal(waypoint = js.Dynamic.literal(index = index, page = page))
  }

  private def expectInvalidState(
    maybePage: Option[Try[String]],
    state: js.Any,
    cause: Throwable = null
  ): Unit = {
    maybePage match {
      case Some(Failure(err: WaypointException)) =>
        err.getMessage shouldBe ("[Waypoint] Unable to deserialize history state: " + json(state))
        err.getCause shouldBe cause
      case other =>
        fail(s"Expected an invalid state error, got: $other")
    }
  }

  describe("encodeState") {

    it("saves our index and page in our field") {
      json(codec.encodeState(5, "hello")) shouldBe """{"waypoint":{"index":5,"page":"hello"}}"""
    }

    it("saves page: null if serializePage returns an empty string") {
      json(codec.encodeState(5, "")) shouldBe """{"waypoint":{"index":5,"page":null}}"""
    }

    it("saves page: null if serializePage returns null") {
      val nullCodec = new HistoryCodec[String](serializePage = _ => null, deserializePage = pageStr => pageStr)
      json(nullCodec.encodeState(5, "hello")) shouldBe """{"waypoint":{"index":5,"page":null}}"""
    }
  }

  describe("encodeIndexOnly") {

    it("saves our index with page: null") {
      json(codec.encodeIndexOnly(5)) shouldBe """{"waypoint":{"index":5,"page":null}}"""
    }
  }

  describe("decodeState") {

    it("decodes our index and page") {
      codec.decodeState(ourState(5, "hello")) shouldBe ((Some(5), Some(Success("hello"))))
    }

    it("decodes what encodeState and encodeIndexOnly save") {
      codec.decodeState(codec.encodeState(5, "hello")) shouldBe ((Some(5), Some(Success("hello"))))
      codec.decodeState(codec.encodeState(5, "")) shouldBe ((Some(5), None))
      codec.decodeState(codec.encodeIndexOnly(5)) shouldBe ((Some(5), None))
    }

    it("decodes our field even if other code added fields next to it") {
      val state = js.Dynamic.literal(foo = 1, waypoint = js.Dynamic.literal(index = 5, page = "hello"))
      codec.decodeState(state) shouldBe ((Some(5), Some(Success("hello"))))
    }

    it("decodes our field in an object without a prototype") {
      val state = js.Dynamic.global.Object.create(null)
      state.waypoint = js.Dynamic.literal(index = 5, page = "hello")
      codec.decodeState(state) shouldBe ((Some(5), Some(Success("hello"))))
    }

    it("decodes an index without a page, without an error") {
      codec.decodeState(ourState(5, null)) shouldBe ((Some(5), None))
      codec.decodeState(ourState(5, js.undefined)) shouldBe ((Some(5), None))
      codec.decodeState(js.Dynamic.literal(waypoint = js.Dynamic.literal(index = 5))) shouldBe ((Some(5), None))
    }

    it("decodes negative and zero indexes") {
      codec.decodeState(ourState(0, "hello")) shouldBe ((Some(0), Some(Success("hello"))))
      codec.decodeState(ourState(-3, "hello")) shouldBe ((Some(-3), Some(Success("hello"))))
    }

    it("keeps the index of an entry whose page fails to decode, and gives the error, with its cause") {
      val state = ourState(5, "bad")
      val (maybeIndex, maybePage) = codec.decodeState(state)
      maybeIndex shouldBe Some(5)
      expectInvalidState(maybePage, state, cause = pageError)
    }

    it("keeps the index, and gives an error, if our page is not a string") {
      val state = ourState(5, 42)
      val (maybeIndex, maybePage) = codec.decodeState(state)
      maybeIndex shouldBe Some(5)
      expectInvalidState(maybePage, state)
    }

    it("gives an error, without an index, if our field is broken") {
      val brokenStates: List[js.Any] = List(
        ourState("5", "hello"), // index is a string
        ourState(1.5, "hello"), // index is not a whole number
        ourState(1e10, "hello"), // index is too big for an Int
        ourState(js.undefined, "hello"), // no index
        ourState(null, "hello"),
        js.Dynamic.literal(waypoint = "hello"), // our field is not an object
        js.Dynamic.literal(waypoint = js.Array(5, "hello")),
        js.Dynamic.literal(waypoint = null)
      )
      brokenStates.foreach { state =>
        withClue(s"${json(state)}: ") {
          val (maybeIndex, maybePage) = codec.decodeState(state)
          maybeIndex shouldBe None
          expectInvalidState(maybePage, state)
        }
      }
    }

    it("gives an error, without throwing, for a broken state that JSON can't encode") {
      // History state can have loops, which `JSON.stringify` can't encode.
      val state = js.Dynamic.literal(waypoint = js.Dynamic.literal(index = "5"))
      state.self = state
      val (maybeIndex, maybePage) = codec.decodeState(state)
      maybeIndex shouldBe None
      maybePage match {
        case Some(Failure(err: WaypointException)) =>
          err.getMessage shouldBe "[Waypoint] Unable to deserialize history state: [object Object]"
          err.getCause shouldBe null
        case other =>
          fail(s"Expected an invalid state error, got: $other")
      }
    }

    it("decodes a string as a whole page, as saved by Waypoint v10.0.0-M7 and older") {
      codec.decodeState("hello") shouldBe ((None, Some(Success("hello"))))
      // The unreleased `index|page` format is not supported.
      codec.decodeState("5|hello") shouldBe ((None, Some(Success("5|hello"))))
    }

    it("gives an error, with its cause, for a string that fails to decode") {
      val (maybeIndex, maybePage) = codec.decodeState("bad")
      maybeIndex shouldBe None
      expectInvalidState(maybePage, "bad", cause = pageError)
    }

    it("gives neither index nor page, and no error, for other code's state without our field") {
      codec.decodeState(js.Dynamic.literal(foo = 1)) shouldBe ((None, None))
      codec.decodeState(js.Dynamic.literal()) shouldBe ((None, None))
      codec.decodeState(7) shouldBe ((None, None))
      codec.decodeState(true) shouldBe ((None, None))
      codec.decodeState(js.Array(1, 2)) shouldBe ((None, None))
      codec.decodeState(new js.Date(0)) shouldBe ((None, None))
    }

    it("gives neither index nor page for null and undefined state") {
      codec.decodeState(null) shouldBe ((None, None))
      codec.decodeState(js.undefined) shouldBe ((None, None))
    }
  }

  describe("decodeIndex") {

    it("reads our index, even if the page fails to decode") {
      codec.decodeIndex(ourState(5, "bad")) shouldBe Some(5)
      codec.decodeIndex(ourState(5, null)) shouldBe Some(5)
      codec.decodeIndex(js.Dynamic.literal(foo = 1, waypoint = js.Dynamic.literal(index = 5))) shouldBe Some(5)
    }

    it("gives None if there's no valid index of ours") {
      codec.decodeIndex(null) shouldBe None
      codec.decodeIndex("5|hello") shouldBe None
      codec.decodeIndex(js.Dynamic.literal(foo = 1)) shouldBe None
      codec.decodeIndex(ourState("5", "hello")) shouldBe None
      codec.decodeIndex(ourState(1.5, "hello")) shouldBe None
      codec.decodeIndex(js.Dynamic.literal(waypoint = 5)) shouldBe None
    }
  }
}

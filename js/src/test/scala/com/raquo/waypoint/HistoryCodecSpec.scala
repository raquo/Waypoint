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
      json(codec.encodeState(Some(5), "hello")) shouldBe """{"waypoint":{"index":5,"page":"hello"}}"""
    }

    it("saves index: null if there's no index") {
      json(codec.encodeState(None, "hello")) shouldBe """{"waypoint":{"index":null,"page":"hello"}}"""
    }

    it("saves page: null if serializePage returns an empty string") {
      json(codec.encodeState(Some(5), "")) shouldBe """{"waypoint":{"index":5,"page":null}}"""
    }

    it("saves page: null if serializePage returns null") {
      val nullCodec = new HistoryCodec[String](serializePage = _ => null, deserializePage = pageStr => pageStr)
      json(nullCodec.encodeState(Some(5), "hello")) shouldBe """{"waypoint":{"index":5,"page":null}}"""
    }
  }

  describe("encodeWithoutPage") {

    it("saves our index with page: null") {
      json(codec.encodeWithoutPage(Some(5))) shouldBe """{"waypoint":{"index":5,"page":null}}"""
    }

    it("saves index: null with page: null if there's no index") {
      json(codec.encodeWithoutPage(None)) shouldBe """{"waypoint":{"index":null,"page":null}}"""
    }
  }

  // `decodePage`, checked together with `decodeIndex` on the same states.
  describe("decodePage") {

    it("decodes our index and page") {
      codec.decodeIndex(ourState(5, "hello")) shouldBe Some(5)
      codec.decodePage(ourState(5, "hello")) shouldBe Some(Success("hello"))
    }

    it("decodes what encodeState and encodeWithoutPage save") {
      codec.decodeIndex(codec.encodeState(Some(5), "hello")) shouldBe Some(5)
      codec.decodePage(codec.encodeState(Some(5), "hello")) shouldBe Some(Success("hello"))
      codec.decodeIndex(codec.encodeState(Some(5), "")) shouldBe Some(5)
      codec.decodePage(codec.encodeState(Some(5), "")) shouldBe None
      codec.decodeIndex(codec.encodeState(None, "hello")) shouldBe None
      codec.decodePage(codec.encodeState(None, "hello")) shouldBe Some(Success("hello"))
      codec.decodeIndex(codec.encodeWithoutPage(Some(5))) shouldBe Some(5)
      codec.decodePage(codec.encodeWithoutPage(Some(5))) shouldBe None
      codec.decodeIndex(codec.encodeWithoutPage(None)) shouldBe None
      codec.decodePage(codec.encodeWithoutPage(None)) shouldBe None
    }

    it("decodes index: null as no index, without an error") {
      codec.decodeIndex(ourState(null, "hello")) shouldBe None
      codec.decodePage(ourState(null, "hello")) shouldBe Some(Success("hello"))
      codec.decodeIndex(ourState(null, null)) shouldBe None
      codec.decodePage(ourState(null, null)) shouldBe None
    }

    it("gives the page error for index: null and a page that fails to decode") {
      val state = ourState(null, "bad")
      val maybeIndex = codec.decodeIndex(state)
      val maybePage = codec.decodePage(state)
      maybeIndex shouldBe None
      expectInvalidState(maybePage, state, cause = pageError)
    }

    it("decodes our field even if other code added fields next to it") {
      val state = js.Dynamic.literal(foo = 1, waypoint = js.Dynamic.literal(index = 5, page = "hello"))
      codec.decodeIndex(state) shouldBe Some(5)
      codec.decodePage(state) shouldBe Some(Success("hello"))
    }

    it("decodes our field in an object without a prototype") {
      val state = js.Dynamic.global.Object.create(null)
      state.waypoint = js.Dynamic.literal(index = 5, page = "hello")
      codec.decodeIndex(state) shouldBe Some(5)
      codec.decodePage(state) shouldBe Some(Success("hello"))
    }

    it("decodes an index without a page, without an error") {
      codec.decodeIndex(ourState(5, null)) shouldBe Some(5)
      codec.decodePage(ourState(5, null)) shouldBe None
      codec.decodeIndex(ourState(5, js.undefined)) shouldBe Some(5)
      codec.decodePage(ourState(5, js.undefined)) shouldBe None
      codec.decodeIndex(js.Dynamic.literal(waypoint = js.Dynamic.literal(index = 5))) shouldBe Some(5)
      codec.decodePage(js.Dynamic.literal(waypoint = js.Dynamic.literal(index = 5))) shouldBe None
    }

    it("decodes negative and zero indexes") {
      codec.decodeIndex(ourState(0, "hello")) shouldBe Some(0)
      codec.decodePage(ourState(0, "hello")) shouldBe Some(Success("hello"))
      codec.decodeIndex(ourState(-3, "hello")) shouldBe Some(-3)
      codec.decodePage(ourState(-3, "hello")) shouldBe Some(Success("hello"))
    }

    it("keeps the index of an entry whose page fails to decode, and gives the error, with its cause") {
      val state = ourState(5, "bad")
      val maybeIndex = codec.decodeIndex(state)
      val maybePage = codec.decodePage(state)
      maybeIndex shouldBe Some(5)
      expectInvalidState(maybePage, state, cause = pageError)
    }

    it("keeps the index, and gives an error, if our page is not a string") {
      val state = ourState(5, 42)
      val maybeIndex = codec.decodeIndex(state)
      val maybePage = codec.decodePage(state)
      maybeIndex shouldBe Some(5)
      expectInvalidState(maybePage, state)
    }

    it("gives an error, without an index, if our field is broken") {
      val brokenStates: List[js.Any] = List(
        ourState("5", "hello"), // index is a string
        ourState(1.5, "hello"), // index is not a whole number
        ourState(1e10, "hello"), // index is too big for an Int
        ourState(js.undefined, "hello"), // no index
        js.Dynamic.literal(waypoint = "hello"), // our field is not an object
        js.Dynamic.literal(waypoint = js.Array(5, "hello")),
        js.Dynamic.literal(waypoint = null)
      )
      brokenStates.foreach { state =>
        withClue(s"${json(state)}: ") {
          val maybeIndex = codec.decodeIndex(state)
          val maybePage = codec.decodePage(state)
          maybeIndex shouldBe None
          expectInvalidState(maybePage, state)
        }
      }
    }

    it("gives an error, without throwing, for a broken state that JSON can't encode") {
      // History state can have loops, which `JSON.stringify` can't encode.
      val state = js.Dynamic.literal(waypoint = js.Dynamic.literal(index = "5"))
      state.self = state
      val maybeIndex = codec.decodeIndex(state)
      val maybePage = codec.decodePage(state)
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
      codec.decodeIndex("hello") shouldBe None
      codec.decodePage("hello") shouldBe Some(Success("hello"))
      // The unreleased `index|page` format is not supported.
      codec.decodeIndex("5|hello") shouldBe None
      codec.decodePage("5|hello") shouldBe Some(Success("5|hello"))
    }

    it("gives an error, with its cause, for a string that fails to decode") {
      val maybeIndex = codec.decodeIndex("bad")
      val maybePage = codec.decodePage("bad")
      maybeIndex shouldBe None
      expectInvalidState(maybePage, "bad", cause = pageError)
    }

    it("gives neither index nor page, and no error, for other code's state without our field") {
      codec.decodeIndex(js.Dynamic.literal(foo = 1)) shouldBe None
      codec.decodePage(js.Dynamic.literal(foo = 1)) shouldBe None
      codec.decodeIndex(js.Dynamic.literal()) shouldBe None
      codec.decodePage(js.Dynamic.literal()) shouldBe None
      codec.decodeIndex(7) shouldBe None
      codec.decodePage(7) shouldBe None
      codec.decodeIndex(true) shouldBe None
      codec.decodePage(true) shouldBe None
      codec.decodeIndex(js.Array(1, 2)) shouldBe None
      codec.decodePage(js.Array(1, 2)) shouldBe None
      codec.decodeIndex(new js.Date(0)) shouldBe None
      codec.decodePage(new js.Date(0)) shouldBe None
    }

    it("gives neither index nor page for null and undefined state") {
      codec.decodeIndex(null) shouldBe None
      codec.decodePage(null) shouldBe None
      codec.decodeIndex(js.undefined) shouldBe None
      codec.decodePage(js.undefined) shouldBe None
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
      codec.decodeIndex(ourState(null, "hello")) shouldBe None
    }
  }
}

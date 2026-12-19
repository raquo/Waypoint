package com.raquo.waypoint.browser

import com.raquo.laminar.api.L._
import com.raquo.waypoint.{NavigationEvent, Router}
import com.raquo.waypoint.fixtures.{AppPage, HistoryProbe, HistorySpy}
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.navigation.NavigationKind
import org.scalactic
import org.scalatest.Assertion
import org.scalajs.dom

import scala.scalajs.js

/** Pages that the codec can't serialize: `serializePage` throws, or returns an empty string.
  * The router then saves only the index in the history entry, and when the user goes
  * Back / Forward to that entry, it gets the page from the entry's URL.
  *
  * See [[BrowserNavigationSpec]] for how these tests work.
  */
class IndexOnlyEntrySpec extends BrowserNavigationSpec {

  /** Like `expectCurrent`, but the entry must have only the index, no page. */
  private def expectIndexOnly(
    router: Router[AppPage],
    page: AppPage,
    relativeUrl: String,
    navigationIndex: js.Any
  )(implicit
    pos: scalactic.source.Position
  ): Assertion = {
    router.currentPageSignal.now() shouldBe page
    dom.window.location.href shouldBe (origin + relativeUrl)
    HistoryProbe.stateJson shouldBe js.JSON.stringify(ourState(navigationIndex, pageStr = null))
  }

  /** A codec that throws for `failPage`, but only while `fail()` is true. */
  private def failingSerializer(failPage: AppPage, fail: () => Boolean = () => true): AppPage => String = {
    page =>
      if (fail() && page == failPage) {
        throw new Exception(s"Test codec failed to encode $page")
      } else {
        serializePage(page)
      }
  }

  it("on push, saves only the index if the page fails to encode, and still knows Back from Forward") {
    var prevent = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(
      preventNavigation = { ev =>
        asked = asked :+ ev
        EventStream.fromValue(prevent)
      },
      codecSerializePage = failingSerializer(LoginPage)
    )

    router.pushState(LoginPage) // index 1
    expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 1)
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test codec failed to encode LoginPage")

    router.pushState(SignupPage) // index 2
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)

    HistorySpy.useAsync { spy =>
      prevent = true
      HistoryProbe
        .afterPopStates(2) { spy.browserBack() }
        .map { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test"),
            NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
          )
          withClue("a prevented Back must be undone by going one entry forward: ") {
            spy.moves shouldBe List(1)
          }
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          withClue("an entry with only the index is not an error: ") {
            takeUnhandledErrors() shouldBe Nil
          }
        }
        .flatMap { _ =>
          prevent = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked.drop(3) shouldBe List(
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
            )
            expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 1)
            withClue("the Back saves the page again, which fails again: ") {
              takeUnhandledErrors().map(_.getMessage) shouldBe List("Test codec failed to encode LoginPage")
            }
          }
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            asked.drop(4) shouldBe List(
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test")
            )
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("on replace, saves only the index if the page fails to encode") {
    val router = makeRouter(codecSerializePage = failingSerializer(LoginPage))
    val entriesBefore = HistoryProbe.length

    router.replaceState(LoginPage)

    expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 0)
    HistoryProbe.length shouldBe entriesBefore
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test codec failed to encode LoginPage")

    router.pushState(SignupPage)
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
  }

  it("on a hash change, saves only the index if the page fails to encode, and still knows Back from Forward") {
    var failEncoding = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(
      preventNavigation = { ev =>
        asked = asked :+ ev
        EventStream.fromValue(false) // allow everything
      },
      codecSerializePage = failingSerializer(LibraryPage(700), () => failEncoding)
    )
    failEncoding = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { dom.window.location.hash = "#section" }
        .map { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), LibraryPage(700), NavigationKind.HashChange, "/app/library/700#section")
          )
          expectIndexOnly(router, LibraryPage(700), "/app/library/700#section", navigationIndex = 1)
          takeUnhandledErrors().map(_.getMessage) shouldBe List("Test codec failed to encode LibraryPage(700)")

          router.pushState(SignupPage) // index 2
          asked.drop(1) shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), SignupPage, NavigationKind.Push, "/signup/test")
          )
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked.drop(2) shouldBe List(
              NavigationEvent[AppPage](SignupPage, LibraryPage(700), NavigationKind.Back, "/app/library/700#section")
            )
            expectIndexOnly(router, LibraryPage(700), "/app/library/700#section", navigationIndex = 1)
            withClue("the Back saves the page again, which fails again: ") {
              takeUnhandledErrors().map(_.getMessage) shouldBe List("Test codec failed to encode LibraryPage(700)")
            }
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("on initial load, shows the page, and saves only the index if the page fails to encode") {
    val router = makeRouter(codecSerializePage = failingSerializer(LibraryPage(700)))

    expectIndexOnly(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test codec failed to encode LibraryPage(700)")

    router.pushState(SignupPage)
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1)
  }

  it("on initial load on a URL that matches no route, saves only the index if the fallback page fails to encode") {
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(
      preventNavigation = { ev =>
        asked = asked :+ ev
        EventStream.fromValue(false) // allow everything
      },
      routeFallback = _ => HomePage,
      initialRelativeUrl = "/nope/not-a-route",
      codecSerializePage = failingSerializer(HomePage)
    )

    expectIndexOnly(router, HomePage, "/nope/not-a-route", navigationIndex = 0)
    takeUnhandledErrors().map(_.getMessage) shouldBe List("Test codec failed to encode HomePage")

    router.pushState(LoginPage) // index 1

    HistorySpy.useAsync { spy =>
      HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
        asked shouldBe List(
          NavigationEvent[AppPage](HomePage, LoginPage, NavigationKind.Push, "/hello/login"),
          NavigationEvent[AppPage](LoginPage, HomePage, NavigationKind.Back, "/nope/not-a-route")
        )
        expectIndexOnly(router, HomePage, "/nope/not-a-route", navigationIndex = 0)
        withClue("the Back saves the page again, which fails again: ") {
          takeUnhandledErrors().map(_.getMessage) shouldBe List("Test codec failed to encode HomePage")
        }
        spy.moves shouldBe Nil
      }
    }
  }

  it("saves only the index, without an error, if serializePage returns an empty string") {
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(
      preventNavigation = { ev =>
        asked = asked :+ ev
        EventStream.fromValue(false) // allow everything
      },
      codecSerializePage = page => {
        if (page == LoginPage) {
          ""
        } else {
          serializePage(page)
        }
      }
    )

    router.pushState(LoginPage) // index 1
    expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 1)
    router.pushState(SignupPage) // index 2

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test"),
            NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
          )
          expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 1)
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            asked.drop(3) shouldBe List(
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test")
            )
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("on Back to an entry whose page decodes but fails to encode, saves only the index") {
    var failEncoding = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(
      preventNavigation = { ev =>
        asked = asked :+ ev
        EventStream.fromValue(false) // allow everything
      },
      codecSerializePage = failingSerializer(LoginPage, () => failEncoding)
    )

    router.pushState(LoginPage) // index 1
    // An "old format" that still decodes (extra spaces), so that the entry has a working page
    // that the router could have kept.
    dom.window.history.replaceState(ourState(1, " " + serializePage(LoginPage)), "", "/hello/login")
    router.pushState(SignupPage) // index 2
    failEncoding = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test"),
            NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
          )
          expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 1)
          takeUnhandledErrors().map(_.getMessage) shouldBe List("Test codec failed to encode LoginPage")
          spy.moves shouldBe Nil
        }
        .flatMap { _ =>
          // The router has the right index: Forward is still a Forward, and works normally.
          failEncoding = false
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            asked.drop(3) shouldBe List(
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test")
            )
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("on Back to an entry saved by Waypoint v10.0.0-M7 or older whose page fails to encode, saves neither index nor page") {
    // The old format is just the serialized page, without our index.
    dom.window.history.pushState(serializePage(TextPage("foreign")), "", "/app/test/foreign")

    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(
      preventNavigation = { ev =>
        asked = asked :+ ev
        EventStream.fromValue(false) // allow everything
      },
      codecSerializePage = failingSerializer(TextPage("foreign"))
    ) // index 0, after the entry above

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          asked shouldBe Nil // We don't ask the guard about moves onto entries without our index.
          withClue("the page comes from the entry, which then has neither index nor page: ") {
            expectIndexOnly(router, TextPage("foreign"), "/app/test/foreign", navigationIndex = null)
          }
          takeUnhandledErrors().map(_.getMessage) shouldBe List("Test codec failed to encode TextPage(foreign)")
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            asked shouldBe Nil
            expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
          }
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked shouldBe Nil
            withClue("the page now comes from the URL, without a decode error: ") {
              expectIndexOnly(router, TextPage("foreign"), "/app/test/foreign", navigationIndex = null)
              takeUnhandledErrors().map(_.getMessage) shouldBe List("Test codec failed to encode TextPage(foreign)")
            }
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("on Back to an entry whose page neither decodes nor encodes, saves only the index") {
    var failEncoding = false
    var asked = List.empty[NavigationEvent[AppPage]]
    val router = makeRouter(
      preventNavigation = { ev =>
        asked = asked :+ ev
        EventStream.fromValue(false) // allow everything
      },
      codecSerializePage = failingSerializer(LoginPage, () => failEncoding)
    )

    router.pushState(LoginPage) // index 1
    dom.window.history.replaceState(ourState(1, "{not a page"), "", "/hello/login")
    router.pushState(SignupPage) // index 2
    failEncoding = true

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          asked shouldBe List(
            NavigationEvent[AppPage](LibraryPage(700), LoginPage, NavigationKind.Push, "/hello/login"),
            NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Push, "/signup/test"),
            NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
          )
          expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 1)
          takeUnhandledErrors().map(_.getMessage) shouldBe List(
            """[Waypoint] Unable to deserialize history state: {"waypoint":{"index":1,"page":"{not a page"}}""",
            "Test codec failed to encode LoginPage"
          )
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
            asked.drop(3) shouldBe List(
              NavigationEvent[AppPage](LoginPage, SignupPage, NavigationKind.Forward, "/signup/test")
            )
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          }
        }
        .flatMap { _ =>
          HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
            asked.drop(4) shouldBe List(
              NavigationEvent[AppPage](SignupPage, LoginPage, NavigationKind.Back, "/hello/login")
            )
            expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 1)
            withClue("the second visit reports only the encode error, not the decode error: ") {
              takeUnhandledErrors().map(_.getMessage) shouldBe List("Test codec failed to encode LoginPage")
            }
            spy.moves shouldBe Nil
          }
        }
    }
  }

  it("on load, keeps the index of an entry with only the index, and saves the page into it") {
    dom.window.history.pushState(ourState(5, pageStr = null), "", "/hello/login")
    val router = reloadRouter()
    expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 5)

    router.pushState(SignupPage)
    expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 6)
  }
}

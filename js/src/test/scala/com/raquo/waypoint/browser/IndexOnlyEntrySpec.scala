package com.raquo.waypoint.browser

import com.raquo.airstream.core.AirstreamError
import com.raquo.laminar.api.L._
import com.raquo.waypoint.Router
import com.raquo.waypoint.fixtures.{AppPage, HistoryProbe, HistorySpy}
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.navigation.NavigationKind
import org.scalactic
import org.scalatest.Assertion
import org.scalajs.dom

import scala.collection.mutable
import scala.concurrent.Future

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
    navigationIndex: Int
  )(implicit
    pos: scalactic.source.Position
  ): Assertion = {
    router.currentPageSignal.now() shouldBe page
    dom.window.location.href shouldBe (origin + relativeUrl)
    HistoryProbe.rawState shouldBe Some(s"$navigationIndex|")
  }

  /** Collects unhandled errors instead of printing them, for the duration of `body`. */
  private def withErrors(
    body: mutable.Buffer[String] => Future[Assertion]
  ): Future[Assertion] = {
    val errors = mutable.Buffer[String]()
    val errorCallback = (e: Throwable) => { errors += e.getMessage; () }
    AirstreamError.registerUnhandledErrorCallback(errorCallback)
    AirstreamError.unregisterUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
    Future(body(errors)).flatten.transform { res =>
      AirstreamError.registerUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
      AirstreamError.unregisterUnhandledErrorCallback(errorCallback)
      res
    }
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
    withErrors { errors =>
      var prevent = false
      var kinds = List.empty[NavigationKind]
      val router = makeRouter(
        preventNavigation = { ev =>
          kinds = kinds :+ ev.kind
          EventStream.fromValue(prevent)
        },
        codecSerializePage = failingSerializer(LoginPage)
      )

      router.pushState(LoginPage) // index 1
      expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 1)
      errors shouldBe List("Test codec failed to encode LoginPage")

      router.pushState(SignupPage) // index 2
      expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)

      HistorySpy.useAsync { spy =>
        prevent = true
        HistoryProbe
          .afterPopStates(2) { spy.browserBack() }
          .map { _ =>
            kinds.lastOption shouldBe Some(NavigationKind.Back)
            withClue("a prevented Back must be undone by going one entry forward: ") {
              spy.moves shouldBe List(1)
            }
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            withClue("an entry with only the index is not an error: ") {
              errors should have size 1
            }
          }
          .flatMap { _ =>
            prevent = false
            spy.reset()
            HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
              kinds.lastOption shouldBe Some(NavigationKind.Back)
              expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 1)
              withClue("the Back saves the page again, which fails again: ") {
                errors shouldBe List.fill(2)("Test codec failed to encode LoginPage")
              }
            }
          }
          .flatMap { _ =>
            HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
              kinds.lastOption shouldBe Some(NavigationKind.Forward)
              expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
              errors should have size 2
              spy.moves shouldBe Nil
            }
          }
      }
    }
  }

  it("on replace, saves only the index if the page fails to encode") {
    withErrors { errors =>
      val router = makeRouter(codecSerializePage = failingSerializer(LoginPage))
      val entriesBefore = HistoryProbe.length

      router.replaceState(LoginPage)

      expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 0)
      HistoryProbe.length shouldBe entriesBefore
      errors shouldBe List("Test codec failed to encode LoginPage")

      router.pushState(SignupPage)
      Future.successful(expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1))
    }
  }

  it("on a hash change, saves only the index if the page fails to encode, and still knows Back from Forward") {
    withErrors { errors =>
      var failEncoding = false
      var kinds = List.empty[NavigationKind]
      val router = makeRouter(
        preventNavigation = { ev =>
          kinds = kinds :+ ev.kind
          EventStream.fromValue(false) // allow everything
        },
        codecSerializePage = failingSerializer(LibraryPage(700), () => failEncoding)
      )
      failEncoding = true

      HistorySpy.useAsync { spy =>
        HistoryProbe
          .afterPopStates(1) { dom.window.location.hash = "#section" }
          .map { _ =>
            kinds shouldBe List(NavigationKind.HashChange)
            expectIndexOnly(router, LibraryPage(700), "/app/library/700#section", navigationIndex = 1)
            errors shouldBe List("Test codec failed to encode LibraryPage(700)")

            router.pushState(SignupPage) // index 2
            expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
          }
          .flatMap { _ =>
            HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
              kinds.lastOption shouldBe Some(NavigationKind.Back)
              expectIndexOnly(router, LibraryPage(700), "/app/library/700#section", navigationIndex = 1)
              errors should have size 2 // the Back saves the page again, which fails again
              spy.moves shouldBe Nil
            }
          }
      }
    }
  }

  it("on initial load, shows the page, and saves only the index if the page fails to encode") {
    withErrors { errors =>
      val router = makeRouter(codecSerializePage = failingSerializer(LibraryPage(700)))

      expectIndexOnly(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
      errors shouldBe List("Test codec failed to encode LibraryPage(700)")

      router.pushState(SignupPage)
      Future.successful(expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 1))
    }
  }

  it("on initial load on a URL that matches no route, saves only the index if the fallback page fails to encode") {
    withErrors { errors =>
      var kinds = List.empty[NavigationKind]
      val router = makeRouter(
        preventNavigation = { ev =>
          kinds = kinds :+ ev.kind
          EventStream.fromValue(false) // allow everything
        },
        routeFallback = _ => HomePage,
        initialRelativeUrl = "/nope/not-a-route",
        codecSerializePage = failingSerializer(HomePage)
      )

      expectIndexOnly(router, HomePage, "/nope/not-a-route", navigationIndex = 0)
      errors shouldBe List("Test codec failed to encode HomePage")

      router.pushState(LoginPage) // index 1

      HistorySpy.useAsync { spy =>
        HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
          kinds.lastOption shouldBe Some(NavigationKind.Back)
          expectIndexOnly(router, HomePage, "/nope/not-a-route", navigationIndex = 0)
          spy.moves shouldBe Nil
        }
      }
    }
  }

  it("saves only the index, without an error, if serializePage returns an empty string") {
    withErrors { errors =>
      var kinds = List.empty[NavigationKind]
      val router = makeRouter(
        preventNavigation = { ev =>
          kinds = kinds :+ ev.kind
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
            kinds.lastOption shouldBe Some(NavigationKind.Back)
            expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 1)
          }
          .flatMap { _ =>
            HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
              kinds.lastOption shouldBe Some(NavigationKind.Forward)
              expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
              errors shouldBe Nil
              spy.moves shouldBe Nil
            }
          }
      }
    }
  }

  it("on Back to an entry whose page neither decodes nor encodes, saves only the index") {
    withErrors { errors =>
      var failEncoding = false
      var kinds = List.empty[NavigationKind]
      val router = makeRouter(
        preventNavigation = { ev =>
          kinds = kinds :+ ev.kind
          EventStream.fromValue(false) // allow everything
        },
        codecSerializePage = failingSerializer(LoginPage, () => failEncoding)
      )

      router.pushState(LoginPage) // index 1
      dom.window.history.replaceState("1|{not a page", "", "/hello/login")
      router.pushState(SignupPage) // index 2
      failEncoding = true

      HistorySpy.useAsync { spy =>
        HistoryProbe
          .afterPopStates(1) { spy.browserBack() }
          .map { _ =>
            kinds.lastOption shouldBe Some(NavigationKind.Back)
            expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 1)
            errors.size shouldBe 2
            errors.head should startWith("[Waypoint] Unable to deserialize history state")
            errors(1) shouldBe "Test codec failed to encode LoginPage"
          }
          .flatMap { _ =>
            HistoryProbe.afterPopStates(1) { spy.browserForward() }.map { _ =>
              expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
            }
          }
          .flatMap { _ =>
            HistoryProbe.afterPopStates(1) { spy.browserBack() }.map { _ =>
              kinds.lastOption shouldBe Some(NavigationKind.Back)
              expectIndexOnly(router, LoginPage, "/hello/login", navigationIndex = 1)
              withClue("the second visit reports only the encode error, not the decode error: ") {
                errors.size shouldBe 3
                errors(2) shouldBe "Test codec failed to encode LoginPage"
              }
              spy.moves shouldBe Nil
            }
          }
      }
    }
  }

  it("on load, keeps the index of an entry with only the index, and saves the page into it") {
    withErrors { errors =>
      dom.window.history.pushState("5|", "", "/hello/login")
      val router = reloadRouter()
      expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 5)
      errors shouldBe Nil

      router.pushState(SignupPage)
      Future.successful(expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 6))
    }
  }
}

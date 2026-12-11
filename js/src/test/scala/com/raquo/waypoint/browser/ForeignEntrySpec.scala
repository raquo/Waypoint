package com.raquo.waypoint.browser

import com.raquo.airstream.core.AirstreamError
import com.raquo.laminar.api.L._
import com.raquo.waypoint.fixtures.{HistoryProbe, HistorySpy}
import com.raquo.waypoint.fixtures.AppPage._
import com.raquo.waypoint.navigation.NavigationKind
import org.scalajs.dom

import scala.collection.mutable

/** Entries without valid state of ours: hash change entries that the browser creates, the
  * initial entry when its URL matched no route (the router saves no state there), and entries
  * whose state we can't decode.
  *
  * See [[BrowserNavigationSpec]] for how these tests work.
  */
class ForeignEntrySpec extends BrowserNavigationSpec {

  it("recognizes its own undo even when it lands on an entry it never stamped") {

    // The router only stamps the initial entry when the initial URL matches a route, so after a
    // fallback there is no index on it to match an undo against — only the URL. Without that
    // match the router would read its own undo as a fresh hash change, prevent that too, and
    // bounce backwards until it fell out of the document.
    var prevent = false
    val router = makeRouter(
      preventNavigation = _ => EventStream.fromValue(prevent),
      routeFallback = _ => HomePage,
      initialRelativeUrl = "/nope/not-a-route"
    )

    router.currentPageSignal.now() shouldBe HomePage
    withClue("this test is pointless unless the initial entry really is unstamped: ") {
      HistoryProbe.rawState shouldBe None
    }

    HistorySpy.useAsync { spy =>
      prevent = true
      HistoryProbe
        .afterPopStates(2) { dom.window.location.hash = "#section" }
        .map { _ =>
          spy.moves shouldBe List(-1)
          dom.window.location.href shouldBe (origin + "/nope/not-a-route")
          router.currentPageSignal.now() shouldBe HomePage
        }
    }
  }

  it("prevents a real hash change, undoes it by going back, and allows a later hash change") {

    var prevent = false
    var kinds = List.empty[NavigationKind]
    val router = makeRouter(preventNavigation = { ev =>
      kinds = kinds :+ ev.kind
      EventStream.fromValue(prevent)
    })

    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)

    HistorySpy.useAsync { spy =>
      prevent = true

      // A hash change is not a navigation the router made: the browser appends a history entry
      // with a null state and fires a popstate for it, which is how the router recognizes it.
      // Undoing it means going back, and that produces the second popstate we wait for.
      HistoryProbe
        .afterPopStates(2) { dom.window.location.hash = "#section" }
        .map { _ =>
          kinds.lastOption shouldBe Some(NavigationKind.HashChange)
          withClue("a prevented hash change must be undone by going one entry back: ") {
            spy.moves shouldBe List(-1)
          }
          expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)
        }
        .flatMap { _ =>
          prevent = false
          spy.reset()
          HistoryProbe.afterPopStates(1) { dom.window.location.hash = "#section" }.map { _ =>
            // An allowed hash change is committed by re-stamping the entry the browser created,
            // so that a later Back / Forward to it can be recognized like any other.
            expectCurrent(router, LibraryPage(700), "/app/library/700#section", navigationIndex = 1)
            withClue("an allowed navigation must not be undone: ") {
              spy.moves shouldBe Nil
            }
          }
        }
    }
  }

  it("recovers from an undecodable history state by routing from the URL, reports it, and re-stamps the entry") {

    // A same-document history entry holds non-null state the codec can't decode (here a bare
    // string with no `index|` prefix). On popState onto it, the URL is authoritative, so the
    // router recovers the page from the URL rather than throwing, reports the decode failure via
    // Airstream unhandled errors, and re-stamps the entry so a later back / forward decodes it.
    val unhandledErrors = mutable.Buffer[Throwable]()
    val errorCallback = (e: Throwable) => { unhandledErrors += e; () }

    AirstreamError.registerUnhandledErrorCallback(errorCallback)
    AirstreamError.unregisterUnhandledErrorCallback(AirstreamError.consoleErrorCallback)

    // An entry with undecodable state at a URL that matches a route, with the app's own entry
    // pushed on top of it (makeRouter pushes `/app/library/700`), leaving it one Back away.
    dom.window.history.pushState("undecodable-state-without-index", "", "/hello/login")

    val router = makeRouter(preventNavigation = _ => EventStream.fromValue(false)) // allow everything
    expectCurrent(router, LibraryPage(700), "/app/library/700", navigationIndex = 0)

    HistorySpy.useAsync { spy =>
      HistoryProbe
        .afterPopStates(1) { spy.browserBack() }
        .map { _ =>
          // Landed on the undecodable entry: the page is recovered from the URL, not the state,
          // and expectCurrent also confirms the entry was re-stamped as `1|LoginPage`.
          expectCurrent(router, LoginPage, "/hello/login", navigationIndex = 1)

          withClue("the decode failure must be reported exactly once, and not swallowed: ") {
            unhandledErrors.map(_.getMessage) should have size 1
          }
          unhandledErrors.head.getMessage should include("Unable to deserialize history state")

          withClue("an allowed recovery must not move the browser: ") {
            spy.moves shouldBe Nil
          }

          // Not wedged: an ordinary navigation still works, building on the recovered index.
          router.pushState(SignupPage)
          expectCurrent(router, SignupPage, "/signup/test", navigationIndex = 2)
        }
    }.transform { res =>
      AirstreamError.registerUnhandledErrorCallback(AirstreamError.consoleErrorCallback)
      AirstreamError.unregisterUnhandledErrorCallback(errorCallback)
      res
    }
  }
}
